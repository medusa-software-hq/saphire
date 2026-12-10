package software.medusa.saphire.backend.remote

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import java.util.EnumSet
import org.apache.sshd.client.channel.ChannelExec
import org.apache.sshd.client.channel.ClientChannelEvent
import software.medusa.saphire.backend.agent.Cancellation

/** Where the repositories are on every server, under the user's home. */
const val reposDirectory = "~/work/repos"

/** A repository's name: one directory of [reposDirectory]. */
val repoNamePattern = Regex("^[A-Za-z0-9_][A-Za-z0-9._-]{0,99}$")

private const val heads = "refs/heads/"

private const val tags = "refs/tags/"

/** How long a sync may take, end to end. */
private val syncTimeout: Duration = Duration.ofMinutes(30)

private val setupTimeout: Duration = Duration.ofMinutes(1)

private val closeTimeout: Duration = Duration.ofSeconds(5)

/** What Git's servers are told this is. */
private const val agentCapability = "agent=saphire"

private const val keptErrorsHalf = 4096

/** As much of a line as tells an ACK or a NAK. */
private const val ackLength = 4

private const val sha1Length = 40

private const val sha256Length = 64

private const val sideBandData = 1

private const val sideBandProgress = 2

private const val sideBandError = 3

/** What a sync did, ref by ref. */
data class SyncResult(
    val updated: List<String>,
    val deleted: List<String>,
    /** Tags the target has already, pointing elsewhere, which were left as they are. */
    val keptTags: List<String>,
    /** Refs the target refused to change, with why. */
    val refused: Map<String, String>,
    /** How long the pack of new objects was. */
    val packBytes: Long,
)

/** A change of a ref, as `git receive-pack` is asked to make it. */
private data class RefUpdate(val old: String, val new: String, val ref: String)

/**
 * Copies repository [repo]'s Git objects and refs from server [from] to server [to], in Saphire's
 * memory: `git upload-pack` on [from] and `git receive-pack` on [to] each run in a channel of their
 * server's session, and Saphire speaks Git's protocol to both, passing the pack of objects [to]
 * lacks from one to the other as it comes, writing nothing of it to this machine's disk.
 *
 * [from]'s branches become `refs/remotes/<from>/<branch>` on [to], as a fetch would name them;
 * branches there that [from] no longer has are deleted. [to]'s own branches, its checkouts, its
 * index and its working tree are left as they are. Tags [to] lacks are copied; a tag it has,
 * pointing elsewhere, is kept. A repository missing on [to] is made with `git init`; one missing
 * on [from] fails the sync, before anything is made on [to].
 */
fun Connections.gitSync(
    from: String,
    to: String,
    repo: String,
    cancellation: Cancellation,
): SyncResult {
  require(repoNamePattern.matches(repo)) { "Not a repository's name: `$repo`" }
  if (from == to) throw RemoteException("A repository is synced from one server to another")
  val path = "$reposDirectory/$repo"

  checkSource(from, repo, path, cancellation)
  val init =
      exec(
          to,
          "mkdir -p $reposDirectory && { test -e $path || git init -q $path; }",
          setupTimeout,
          cancellation,
      )
  if (init.exitStatus != 0) {
    throw RemoteException("Making `$path` on `$to` failed: ${init.output.trim()}")
  }

  val source = GitProcess.start(this, from, "git upload-pack $path")
  val target =
      try {
        GitProcess.start(this, to, "git receive-pack $path")
      } catch (exception: IOException) {
        source.close()
        throw exception
      }
  val both = AutoCloseable {
    target.close()
    source.close()
  }
  return cancellation.closingOnCancel(both) { sync(from, source, target) }
}

/** What the check of the source exits with when there's nothing at the repository's path. */
private const val missingStatus = 3

/** What it exits with when what's there isn't a Git repository. */
private const val notGitStatus = 4

/**
 * Fails, saying so plainly, unless [from] has repository [repo] at [path], before anything is made
 * on the target; Git itself would say only that it "does not appear to be a git repository".
 */
private fun Connections.checkSource(
    from: String,
    repo: String,
    path: String,
    cancellation: Cancellation,
) {
  val check =
      exec(
          from,
          // The repository must be the directory itself, as for `git upload-pack`, not one around it
          "test -e $path || exit $missingStatus; " +
              "dir=\$(cd $path && pwd -P) && " +
              "git=\$(git -C $path rev-parse --absolute-git-dir 2>/dev/null) && " +
              "{ [ \"\$git\" = \"\$dir\" ] || [ \"\$git\" = \"\$dir/.git\" ]; } || " +
              "exit $notGitStatus",
          setupTimeout,
          cancellation,
      )
  when (check.exitStatus) {
    0 -> Unit
    missingStatus ->
        throw RemoteException(
            "`$from` has no repository `$repo`: there's nothing at `$path` there. Clone it there " +
                "first, or sync it from a server that has it"
        )
    notGitStatus ->
        throw RemoteException("`$path` on `$from` is there, but isn't a Git repository")
    else ->
        throw RemoteException(
            "Checking for `$path` on `$from` failed" +
                check.output.trim().let { if (it.isEmpty()) "" else ": $it" }
        )
  }
}

/** `git upload-pack` or `git receive-pack`, run on a server, with its input and output. */
private class GitProcess(
    private val server: String,
    private val channel: ChannelExec,
    private val errors: HeadAndTail,
) : AutoCloseable {
  val input: OutputStream = channel.invertedIn
  val output: InputStream = channel.invertedOut
  val reader = PktLineReader(output)
  val writer = PktLineWriter(input)

  /** What it says it has, as it starts; [what] names it, if it fails instead. */
  fun advertisement(what: String): Advertisement =
      try {
        Advertisement.read(reader)
      } catch (exception: IOException) {
        throw failure("$what failed", exception)
      }

  /** What it wrote to its errors, as a [RemoteException]. */
  fun failure(what: String, cause: Throwable? = null): RemoteException {
    // Its errors may still be coming, as its output ends
    channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), Duration.ofSeconds(2))
    val said = errors.toString().trim()
    return RemoteException("$what on `$server`" + if (said.isEmpty()) "" else ": $said", cause)
  }

  /** Waits for it to end, and fails unless it ends well. */
  fun awaitSuccess(what: String) {
    channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), syncTimeout)
    val status = channel.exitStatus
    if (status != 0) throw failure("$what ended with status $status")
  }

  override fun close() {
    channel.close(false).await(closeTimeout)
  }

  companion object {
    fun start(connections: Connections, server: String, command: String): GitProcess {
      val channel = connections.session(server).createExecChannel(command)
      val errors = HeadAndTail(keptErrorsHalf)
      channel.err = errors
      channel.open().verify(setupTimeout)
      return GitProcess(server, channel, errors)
    }
  }
}

private fun sync(from: String, source: GitProcess, target: GitProcess): SyncResult {
  val offered = source.advertisement("`git upload-pack`")
  val present = target.advertisement("`git receive-pack`")
  if (offered.objectFormat != present.objectFormat) {
    throw RemoteException(
        "The repositories hash objects differently: ${offered.objectFormat} and " +
            present.objectFormat
    )
  }
  val zero = "0".repeat(if (offered.objectFormat == "sha256") sha256Length else sha1Length)

  val (updates, keptTags) = updatesOf(from, offered, present, zero)
  if (updates.isEmpty()) {
    source.writer.flush()
    target.writer.flush()
    return SyncResult(emptyList(), emptyList(), keptTags, emptyMap(), 0)
  }

  // Only deletions need no objects
  val wants = updates.filter { it.new != zero }.map { it.new }.distinct()
  if (wants.isEmpty()) source.writer.flush() else askForPack(source, offered, present, wants)
  sendUpdates(target, present, updates)

  val packBytes = if (wants.isEmpty()) 0L else passPack(source, target)
  target.input.close()

  val refused = readReport(target)
  if (wants.isNotEmpty()) source.awaitSuccess("`git upload-pack`")
  target.awaitSuccess("`git receive-pack`")

  val done = updates.filter { it.ref !in refused }
  return SyncResult(
      updated = done.filter { it.new != zero }.map { it.ref },
      deleted = done.filter { it.new == zero }.map { it.ref },
      keptTags = keptTags,
      refused = refused,
      packBytes = packBytes,
  )
}

/**
 * Asks upload-pack for a pack of [wants], telling it what the target has: its refs, with all they
 * point to, so the pack holds only what the target lacks.
 */
private fun askForPack(
    source: GitProcess,
    offered: Advertisement,
    present: Advertisement,
    wants: List<String>,
) {
  val capabilities = buildList {
    add(if (offered.can("side-band-64k")) "side-band-64k" else "side-band")
    if (offered.can("ofs-delta") && present.can("ofs-delta")) add("ofs-delta")
    if (offered.can("thin-pack")) add("thin-pack")
    if (offered.can("no-progress")) add("no-progress")
    if (offered.objectFormat != "sha1") add("object-format=${offered.objectFormat}")
    add(agentCapability)
  }
  wants.forEachIndexed { index, oid ->
    source.writer.write(
        if (index == 0) "want $oid ${capabilities.joinToString(" ")}\n" else "want $oid\n"
    )
  }
  source.writer.flush()
  present.refs.values.distinct().forEach { source.writer.write("have $it\n") }
  source.writer.write("done\n")
  source.input.flush()
}

/** Tells receive-pack which refs to change, before the pack, if there's one. */
private fun sendUpdates(target: GitProcess, present: Advertisement, updates: List<RefUpdate>) {
  val capabilities = buildList {
    add("report-status")
    if (present.can("quiet")) add("quiet")
    if (present.objectFormat != "sha1") add("object-format=${present.objectFormat}")
    add(agentCapability)
  }
  updates.forEachIndexed { index, update ->
    val line = "${update.old} ${update.new} ${update.ref}"
    target.writer.write(
        if (index == 0) "$line\u0000${capabilities.joinToString(" ")}\n" else "$line\n"
    )
  }
  target.writer.flush()
}

/** What to change on the target, and the tags it keeps rather than takes. */
private fun updatesOf(
    from: String,
    offered: Advertisement,
    present: Advertisement,
    zero: String,
): Pair<List<RefUpdate>, List<String>> {
  val namespace = "refs/remotes/$from/"
  val wanted =
      offered.refs
          .filterKeys { it.startsWith(heads) }
          .mapKeys { namespace + it.key.removePrefix(heads) }

  val updates = mutableListOf<RefUpdate>()
  for ((ref, oid) in wanted) {
    val current = present.refs[ref]
    if (current != oid) updates += RefUpdate(current ?: zero, oid, ref)
  }
  if (present.can("delete-refs")) {
    for ((ref, oid) in present.refs) {
      if (ref.startsWith(namespace) && ref !in wanted) updates += RefUpdate(oid, zero, ref)
    }
  }

  val keptTags = mutableListOf<String>()
  for ((ref, oid) in offered.refs.filterKeys { it.startsWith(tags) }) {
    when (present.refs[ref]) {
      null -> updates += RefUpdate(zero, oid, ref)
      oid -> Unit
      else -> keptTags += ref
    }
  }
  return updates to keptTags
}

/**
 * Passes the pack upload-pack sends, out of its side band, to receive-pack, as it comes; gives how
 * long it was.
 */
private fun passPack(source: GitProcess, target: GitProcess): Long {
  var bytes = 0L
  var line = source.readPacketOfPack()
  while (line != null) {
    when (line.firstOrNull()?.toInt()) {
      sideBandData -> {
        target.input.write(line, 1, line.size - 1)
        bytes += line.size - 1
      }
      sideBandProgress -> Unit
      sideBandError ->
          throw RemoteException(
              "`git upload-pack` failed: ${String(line, 1, line.size - 1, Charsets.UTF_8).trim()}"
          )
      else -> throw RemoteException("`git upload-pack` said something Saphire doesn't follow")
    }
    line = source.readPacketOfPack()
  }
  target.input.flush()
  return bytes
}

/** The next pkt-line of upload-pack's side band, past its answers to the haves; none at the end. */
private fun GitProcess.readPacketOfPack(): ByteArray? {
  while (true) {
    val line =
        try {
          reader.read()
        } catch (exception: IOException) {
          throw failure("`git upload-pack` stopped sending", exception)
        }
    val text = line?.let { String(it, 0, minOf(it.size, ackLength), Charsets.US_ASCII) }
    if (text == null || !(text.startsWith("ACK ") || text.startsWith("NAK"))) return line
  }
}

/** Reads receive-pack's report, giving the refs it refused, with why. */
private fun readReport(target: GitProcess): Map<String, String> {
  val unpack =
      try {
        target.reader.readText()
      } catch (exception: IOException) {
        throw target.failure("`git receive-pack` failed", exception)
      }
  if (unpack != "unpack ok") {
    throw target.failure("`git receive-pack` couldn't take the objects (${unpack ?: "no report"})")
  }
  val refused = linkedMapOf<String, String>()
  while (true) {
    val line = target.reader.readText() ?: break
    if (line.startsWith("ng ")) {
      val rest = line.removePrefix("ng ")
      refused[rest.substringBefore(' ')] = rest.substringAfter(' ', "refused")
    }
  }
  return refused
}
