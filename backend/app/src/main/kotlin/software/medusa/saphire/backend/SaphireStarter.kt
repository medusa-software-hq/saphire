package software.medusa.saphire.backend

import io.micronaut.context.ApplicationContext
import io.micronaut.runtime.server.EmbeddedServer
import java.nio.file.Path
import java.time.Duration
import software.medusa.saphire.backend.agent.Agent
import software.medusa.saphire.backend.agent.AgentSettings
import software.medusa.saphire.backend.agent.LlmClient
import software.medusa.saphire.backend.agent.LlmSettings
import software.medusa.saphire.backend.agent.RemoteTools
import software.medusa.saphire.backend.agent.Runner
import software.medusa.saphire.backend.agent.Tools
import software.medusa.saphire.backend.api.ConversationController
import software.medusa.saphire.backend.api.HealthController
import software.medusa.saphire.backend.api.RepoController
import software.medusa.saphire.backend.api.ServerController
import software.medusa.saphire.backend.api.ServerFeed
import software.medusa.saphire.backend.remote.Connections
import software.medusa.saphire.backend.remote.SshSettings
import software.medusa.saphire.backend.remote.Workspaces
import software.medusa.saphire.backend.storage.ConversationStore
import software.medusa.saphire.backend.storage.Database
import software.medusa.saphire.backend.storage.JobStore
import software.medusa.saphire.backend.storage.ServerStore
import software.medusa.saphire.backend.storage.SyncStore

/** Saphire, running; closing it stops it, giving back the jobs it was running. */
interface SaphireHandle : AutoCloseable {
  /** The port it listens on. */
  val port: Int
}

/** How often the page following the servers is pinged, so it notices a backend that's gone. */
private const val defaultPingSeconds = 10L

/** The host Saphire listens on: this machine only, as nobody signs in. */
private const val localHost = "127.0.0.1"

/** Saphire starter. */
data object SaphireStarter {
  /**
   * Starts Saphire on [port] (0 for any free one), keeping its data in the SQLite database at
   * [databasePath] and asking the model as [llm] says, all in one process: the API, and the runner
   * that answers the jobs it queues.
   *
   * The schema is brought up to date before the server listens, so no request meets a table that
   * isn't there yet. Every object is made here, before the server starts, so Saphire fails to start
   * rather than at its first request if it can't be wired.
   */
  fun start(
      port: Int,
      databasePath: Path,
      llm: LlmSettings,
      settings: AgentSettings = AgentSettings(),
      ssh: SshSettings = SshSettings(),
      pingInterval: Duration = Duration.ofSeconds(defaultPingSeconds),
  ): SaphireHandle {
    val dataSource = Database.connect(databasePath)

    // A start that fails here must not leave the pool open behind it
    runCatching { Database.migrate(dataSource) }.onFailure { dataSource.close() }.getOrThrow()

    val jobStore = JobStore(dataSource)
    val serverStore = ServerStore(dataSource)
    val syncStore = SyncStore(dataSource)
    val connections = Connections(serverStore, ssh)
    val workspaces = Workspaces(serverStore, connections)
    val tools = Tools(RemoteTools(serverStore, connections, syncStore))
    val agent = Agent(jobStore, LlmClient(llm), tools, settings)
    val runner = Runner(jobStore, agent, settings)

    val context = runCatching {
      ApplicationContext.builder()
          .banner(false)
          .deduceEnvironment(false)
          .eagerInitSingletons(true)
          .singletons(
              HealthController(),
              ConversationController(ConversationStore(dataSource), runner, workspaces),
              ServerController(
                  serverStore,
                  connections,
                  ServerFeed(serverStore, connections),
                  pingInterval,
              ),
              RepoController(serverStore, connections, syncStore),
          )
          .properties(
              mapOf(
                  "micronaut.application.name" to "saphire",
                  "micronaut.server.host" to localHost,
                  "micronaut.server.port" to port,
              )
          )
          .start()
    }
        .onFailure {
          workspaces.close()
          connections.close()
          dataSource.close()
        }
        .getOrThrow()

    val server = runCatching {
      runner.start()
      context.getBean(EmbeddedServer::class.java).start()
    }
        .onFailure {
          runner.close()
          context.close()
          workspaces.close()
          connections.close()
          dataSource.close()
        }
        .getOrThrow()

    return object : SaphireHandle {
      override val port = server.port

      override fun close() {
        server.close()
        context.close()
        runner.close()
        workspaces.close()
        connections.close()
        dataSource.close()
      }
    }
  }
}
