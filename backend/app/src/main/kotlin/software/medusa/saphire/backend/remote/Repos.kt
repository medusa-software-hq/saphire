package software.medusa.saphire.backend.remote

import io.micronaut.serde.annotation.Serdeable
import java.time.Duration
import software.medusa.saphire.backend.agent.Cancellation

/** A Git repository in [reposDirectory] on a server, as it is there now. */
@Serdeable
data class Repo(
    /** Its directory's name. */
    val name: String,
    /** Whether it has no working tree. */
    val bare: Boolean,
    /** The branch HEAD is on; none if it's detached. */
    val branch: String?,
    /** HEAD's commit, abbreviated; none if there are no commits on its branch yet. */
    val commit: String?,
    /** When HEAD's commit was committed, in ms since the epoch. */
    val committedAt: Long?,
    /** How many local branches it has. */
    val branches: Int,
    /** How much room its objects take, as `git count-objects` tells. */
    val sizeBytes: Long,
    /**
     * When something last fetched into it, in ms since the epoch: when `FETCH_HEAD` was last
     * written, which `git fetch` does and a sync doesn't. None if it was never fetched into.
     */
    val fetchedAt: Long?,
)

/** What's in [reposDirectory] on a server: its repositories, and the directories that aren't. */
@Serdeable
data class RepoListing(
    val repos: List<Repo>,
    /** Directories of [reposDirectory] that aren't Git repositories of their own. */
    val otherDirectories: List<String>,
)

private val listTimeout: Duration = Duration.ofSeconds(30)

private const val kibibyte = 1024L

private const val millisPerSecond = 1000L

private const val repoFields = 9

/** Lists the directories of [reposDirectory]; it says how. */
private val listCommand =
    checkNotNull(Repo::class.java.getResource("/remote/list-repos.sh")) {
          "list-repos.sh is missing"
        }
        .readText()

/**
 * What's in [reposDirectory] on server [name], if Saphire is connected to it; none if it isn't. It
 * never connects, so listing the repositories never asks a key to sign.
 */
fun Connections.listRepos(name: String, cancellation: Cancellation = Cancellation()): RepoListing? {
  val result = execIfConnected(name, listCommand, listTimeout, cancellation) ?: return null
  if (result.exitStatus != 0) {
    val why = if (result.timedOut) "took too long" else result.output.trim()
    throw RemoteException("Listing the repositories on `$name` failed: $why")
  }
  val lines = result.output.lines().filter { it.isNotEmpty() }.map { it.split('\t') }
  return RepoListing(
      repos = lines.filter { it.first() == "repo" }.map(::repoOf).sortedBy { it.name },
      otherDirectories = lines.filter { it.first() == "other" }.map { it[1] }.sorted(),
  )
}

private fun repoOf(fields: List<String>): Repo {
  if (fields.size != repoFields) {
    throw RemoteException("Listing the repositories gave a line Saphire doesn't follow")
  }
  return Repo(
      name = fields[1],
      bare = fields[2] == "true",
      branch = fields[3].ifEmpty { null },
      commit = fields[4].ifEmpty { null },
      committedAt = fields[5].toLongOrNull()?.times(millisPerSecond),
      branches = fields[6].trim().toIntOrNull() ?: 0,
      sizeBytes = (fields[7].toLongOrNull() ?: 0) * kibibyte,
      fetchedAt = fields[8].toLongOrNull()?.times(millisPerSecond),
  )
}
