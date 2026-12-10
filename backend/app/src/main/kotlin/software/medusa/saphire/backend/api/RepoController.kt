package software.medusa.saphire.backend.api

import com.fasterxml.jackson.annotation.JsonInclude
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.serde.annotation.Serdeable
import java.util.concurrent.Executors
import software.medusa.saphire.backend.remote.Connections
import software.medusa.saphire.backend.remote.RemoteException
import software.medusa.saphire.backend.remote.Repo
import software.medusa.saphire.backend.remote.listRepos
import software.medusa.saphire.backend.storage.ServerStore
import software.medusa.saphire.backend.storage.Sync
import software.medusa.saphire.backend.storage.SyncStore

/** A repository on a server, with its last sync there from each other server, the latest first. */
@Serdeable
data class RepoView(
    val repo: Repo,
    @field:JsonInclude(JsonInclude.Include.ALWAYS) val syncs: List<Sync>,
)

/**
 * The repositories on one server. Only a server Saphire is connected to is listed: [connected] is
 * false, and there are no [repos], for any other. [error] says why listing them failed, if it did.
 */
@Serdeable
data class ServerRepos(
    val server: String,
    val connected: Boolean,
    val repos: List<RepoView>? = null,
    /** Directories of `~/work/repos` that aren't Git repositories of their own. */
    val otherDirectories: List<String>? = null,
    val error: String? = null,
)

/**
 * The repositories in `~/work/repos` on each server. Listing them never connects to a server, so it
 * never asks a key to sign: the servers Saphire isn't connected to are said to be so, and left out.
 */
@Controller("/api/repos")
@ExecuteOn(TaskExecutors.BLOCKING)
class RepoController(
    private val store: ServerStore,
    private val connections: Connections,
    private val syncs: SyncStore,
) {
  /** Every server, in the order they're shown, each listed at the same time as the others. */
  @Get
  fun list(): List<ServerRepos> =
      Executors.newVirtualThreadPerTaskExecutor().use { threads ->
        store.servers().map { threads.submit<ServerRepos> { reposOn(it.name) } }.map { it.get() }
      }

  private fun reposOn(server: String): ServerRepos =
      try {
        val listing = connections.listRepos(server) ?: return ServerRepos(server, connected = false)
        val synced = syncs.syncsTo(server)
        ServerRepos(
            server,
            connected = true,
            repos = listing.repos.map { RepoView(it, synced[it.name].orEmpty()) },
            otherDirectories = listing.otherDirectories,
        )
      } catch (exception: RemoteException) {
        ServerRepos(server, connected = true, error = exception.message)
      }
}
