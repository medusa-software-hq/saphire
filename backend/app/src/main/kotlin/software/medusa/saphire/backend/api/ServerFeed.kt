package software.medusa.saphire.backend.api

import com.fasterxml.jackson.annotation.JsonInclude
import io.micronaut.serde.annotation.Serdeable
import org.slf4j.LoggerFactory
import reactor.core.publisher.Flux
import reactor.core.publisher.Sinks
import software.medusa.saphire.backend.remote.ConnectionState
import software.medusa.saphire.backend.remote.Connections
import software.medusa.saphire.backend.storage.RemoteServer
import software.medusa.saphire.backend.storage.ServerStore

private val logger = LoggerFactory.getLogger(ServerFeed::class.java)

/** A server, with how Saphire's connection to it is. */
@Serdeable data class ServerView(val server: RemoteServer, val connection: ConnectionState)

/** All the servers, as they are at one moment; none is `[]`, not left out. */
@Serdeable
data class ServersSnapshot(
    @field:JsonInclude(JsonInclude.Include.ALWAYS) val servers: List<ServerView>
)

/**
 * The servers as they are, and as they change: each step of a connection, and each change to their
 * settings, gives the pages that follow them all the servers again. A page that's slow to read them
 * skips to the latest.
 */
class ServerFeed(private val store: ServerStore, private val connections: Connections) {
  private val sink = Sinks.many().replay().latest<ServersSnapshot>()

  init {
    connections.onChange { changed() }
    changed()
  }

  fun servers(): List<ServerView> =
      store.servers().map { ServerView(it, connections.state(it.name)) }

  fun view(name: String): ServerView? =
      store.server(name)?.let { ServerView(it, connections.state(name)) }

  /** The servers now, then each time they change. */
  fun updates(): Flux<ServersSnapshot> = sink.asFlux()

  /** Tells those following the servers that they changed. */
  @Synchronized
  fun changed() {
    try {
      sink.tryEmitNext(ServersSnapshot(servers()))
    } catch (exception: java.sql.SQLException) {
      // As Saphire stops, say
      logger.warn("Couldn't read the servers to tell of a change", exception)
    }
  }
}
