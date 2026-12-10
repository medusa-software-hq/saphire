package software.medusa.saphire.backend.remote

import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import org.slf4j.LoggerFactory
import software.medusa.saphire.backend.agent.Cancellation
import software.medusa.saphire.backend.storage.ServerStore

private val logger = LoggerFactory.getLogger(Workspaces::class.java)

/**
 * Where each conversation's working trees are on every server, under the user's home: one directory
 * for each conversation, so conversations never share a checkout.
 */
const val sessionsDirectory = "~/work/sessions"

/** The directory of [conversationId]'s working trees on every server. */
fun sessionDirectory(conversationId: UUID) = "$sessionsDirectory/$conversationId"

private val removeTimeout: Duration = Duration.ofMinutes(1)

/**
 * The conversations' working trees on the remote servers: Git worktrees of the repositories in
 * [reposDirectory], which the agent makes in each conversation's [sessionDirectory].
 */
class Workspaces(private val store: ServerStore, private val connections: Connections) :
    AutoCloseable {
  private val threads = Executors.newVirtualThreadPerTaskExecutor()

  /**
   * Removes [conversationId]'s working trees, as the conversation was deleted, in the background
   * and as best it can: on the servers Saphire is connected to, so no server is connected to, and
   * no key asked to sign, for it. Their commits and branches stay in the repositories.
   */
  fun removeLater(conversationId: UUID) {
    val connected =
        store
            .servers()
            .map { it.name }
            .filter { connections.state(it).status == ConnectionState.Status.CONNECTED }
    for (server in connected) threads.execute { remove(server, conversationId) }
  }

  /** Removes [conversationId]'s working trees from [server], and Git's records of them. */
  fun remove(server: String, conversationId: UUID) {
    // Every repository forgets the worktrees whose directories are gone, so its branches they had
    // checked out are free again
    val command =
        "rm -rf ${sessionDirectory(conversationId)} || exit; " +
            "for repo in $reposDirectory/*/; do " +
            "if [ -d \"${'$'}repo\" ]; then git -C \"${'$'}repo\" worktree prune; fi; done"
    try {
      val result = connections.exec(server, command, removeTimeout, Cancellation())
      if (result.exitStatus != 0) {
        logger.warn(
            "Removing conversation {}'s working trees on {} failed: {}",
            conversationId,
            server,
            result.output,
        )
      }
    } catch (exception: RemoteException) {
      logger.warn(
          "Removing conversation {}'s working trees on {} failed",
          conversationId,
          server,
          exception,
      )
    }
  }

  override fun close() {
    threads.shutdown()
  }
}
