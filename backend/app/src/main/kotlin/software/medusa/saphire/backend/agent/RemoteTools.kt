package software.medusa.saphire.backend.agent

import java.time.Duration
import java.util.UUID
import software.medusa.saphire.backend.remote.Connections
import software.medusa.saphire.backend.remote.RemoteException
import software.medusa.saphire.backend.remote.exec
import software.medusa.saphire.backend.remote.gitSync
import software.medusa.saphire.backend.remote.repoNamePattern
import software.medusa.saphire.backend.remote.reposDirectory
import software.medusa.saphire.backend.remote.sessionDirectory
import software.medusa.saphire.backend.storage.ServerStore
import software.medusa.saphire.backend.storage.SyncStore

private const val defaultExecSeconds = 600L

private const val maxExecSeconds = 3 * 60 * 60L

/**
 * The agent's tools on the remote servers the user set up: running a command on one, over SSH, and
 * syncing a repository's Git objects from one to another. The agent can reach no other machine
 * through them, this one included.
 */
class RemoteTools(
    private val store: ServerStore,
    private val connections: Connections,
    private val syncs: SyncStore,
) {
  /** The tools, as the model is told of them in conversation [conversationId]. */
  fun definitions(conversationId: UUID): List<ToolDefinition> {
    val servers = store.servers()
    if (servers.isEmpty()) return emptyList()
    val names =
        servers.joinToString(", ") { if (it.primary) "`${it.name}` (primary)" else "`${it.name}`" }
    val serverProperty = { what: String ->
      mapOf("type" to "string", "enum" to servers.map { it.name }, "description" to what)
    }
    val session = sessionDirectory(conversationId)
    return listOf(
        execDefinition(names, session, serverProperty),
        syncDefinition(session, serverProperty),
    )
  }

  private fun execDefinition(
      names: String,
      session: String,
      serverProperty: (String) -> Map<String, Any>,
  ) =
      ToolDefinition(
          ToolFunction(
              "exec",
              "Runs a shell command on a remote server, with its user's shell, in its home " +
                  "directory, with no input and no terminal, and gives what it wrote to its " +
                  "output and errors, and its exit status. The servers are $names; the " +
                  "repositories are in `$reposDirectory/` on each. Use it for git, builds and " +
                  "tests. Each call is a new shell: `cd` in the same command. " +
                  "Other conversations share `$reposDirectory/`, so unless the user says " +
                  "otherwise, don't change files or switch branches there: work in this " +
                  "conversation's own Git worktrees, in `$session/`, made as you first need " +
                  "them, e.g. `git -C $reposDirectory/<repo> worktree add --detach " +
                  "$session/<repo> main`. Git checks a branch out in one worktree at most, so " +
                  "stay detached, or make a branch of your own to commit on.",
              objectOf(
                  "server" to serverProperty("The server to run it on"),
                  "command" to mapOf("type" to "string", "description" to "The command"),
                  "timeout_seconds" to
                      mapOf(
                          "type" to "integer",
                          "description" to
                              "When to stop it; $defaultExecSeconds by default, at most " +
                                  "$maxExecSeconds",
                      ),
                  required = listOf("server", "command"),
              ),
          )
      )

  private fun syncDefinition(session: String, serverProperty: (String) -> Map<String, Any>) =
      ToolDefinition(
          ToolFunction(
              "git_sync",
              "Copies a repository's Git objects and branches from one remote server to " +
                  "another, e.g. to build or test there what was done on the primary. `from`'s " +
                  "branches become `refs/remotes/<from>/<branch>` on `to`, as after a fetch, so " +
                  "check one out in this conversation's worktree there with exec, e.g. `git -C " +
                  "$session/<repo> switch --detach <from>/<branch>`. Nothing else on `to` " +
                  "changes: not its own branches, nor any working tree. Commit to a branch on " +
                  "`from` first: uncommitted work, and commits on no branch, aren't copied. A " +
                  "repository missing on `to` is made.",
              objectOf(
                  "from" to serverProperty("The server to copy from; usually the primary"),
                  "to" to serverProperty("The server to copy to"),
                  "repo" to
                      mapOf(
                          "type" to "string",
                          "description" to "The repository's directory name in `$reposDirectory/`",
                      ),
                  required = listOf("from", "to", "repo"),
              ),
          )
      )

  private fun objectOf(vararg properties: Pair<String, Map<String, Any>>, required: List<String>) =
      mapOf(
          "type" to "object",
          "properties" to properties.toMap(),
          "required" to required,
          "additionalProperties" to false,
      )

  /** Runs [name] if it's one of these tools; none if it isn't. */
  fun call(name: String, arguments: Arguments, cancellation: Cancellation): String? =
      try {
        when (name) {
          "exec" -> exec(arguments, cancellation)
          "git_sync" -> gitSync(arguments, cancellation)
          else -> null
        }
      } catch (exception: RemoteException) {
        throw ToolException(exception.message ?: "The server failed", exception)
      }

  private fun serverIn(arguments: Arguments, name: String): String {
    val server = arguments.string(name)
    if (store.server(server) == null) {
      val servers = store.servers()
      if (servers.isEmpty()) throw ToolException("There are no servers")
      throw ToolException(
          "There's no server `$server`; there are " + servers.joinToString(", ") { "`${it.name}`" }
      )
    }
    return server
  }

  private fun exec(arguments: Arguments, cancellation: Cancellation): String {
    val server = serverIn(arguments, "server")
    val command = arguments.string("command")
    if (command.isBlank()) throw ToolException("The command is empty")
    val seconds = arguments.long("timeout_seconds") ?: defaultExecSeconds
    if (seconds !in 1..maxExecSeconds) {
      throw ToolException("`timeout_seconds` must be from 1 to $maxExecSeconds")
    }

    val result = connections.exec(server, command, Duration.ofSeconds(seconds), cancellation)
    val status =
        when {
          result.timedOut -> "Stopped after $seconds seconds."
          result.exitStatus == null -> "Ended with no exit status, e.g. killed by a signal."
          else -> "Exit status ${result.exitStatus}."
        }
    return if (result.output.isEmpty()) "$status It wrote nothing."
    else "$status It wrote:\n${result.output}"
  }

  private fun gitSync(arguments: Arguments, cancellation: Cancellation): String {
    val from = serverIn(arguments, "from")
    val to = serverIn(arguments, "to")
    val repo = arguments.string("repo")
    if (!repoNamePattern.matches(repo)) {
      throw ToolException("`repo` is a directory name in `$reposDirectory/`, like `my-app`")
    }
    if (from == to) throw ToolException("`from` and `to` are the same server")

    val result = connections.gitSync(from, to, repo, cancellation)
    // Only a sync that took every ref is one `to` is up to date by
    if (result.refused.isEmpty()) syncs.record(to, repo, from)
    return buildString {
      if (result.updated.isEmpty() && result.deleted.isEmpty() && result.refused.isEmpty()) {
        append("`$to` was up to date with `$from`.")
      } else {
        append("Synced `$repo` from `$from` to `$to` (${result.packBytes} bytes of objects).")
      }
      if (result.updated.isNotEmpty()) append("\nUpdated: ${result.updated.joinToString(", ")}")
      if (result.deleted.isNotEmpty()) append("\nDeleted: ${result.deleted.joinToString(", ")}")
      if (result.keptTags.isNotEmpty()) {
        append(
            "\nKept `$to`'s own tags, which point elsewhere: ${result.keptTags.joinToString(", ")}"
        )
      }
      result.refused.forEach { (ref, why) -> append("\nRefused $ref: $why") }
    }
  }
}
