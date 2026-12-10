package software.medusa.saphire.backend.api

import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Delete
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.Put
import io.micronaut.http.sse.Event
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.serde.annotation.Serdeable
import java.time.Duration
import org.reactivestreams.Publisher
import reactor.core.publisher.Flux
import software.medusa.saphire.backend.remote.Connections
import software.medusa.saphire.backend.storage.RemoteServer
import software.medusa.saphire.backend.storage.ServerStore

/** A server as the user sets it up. */
@Serdeable
data class ServerSettings(
    val name: String,
    val host: String,
    val port: Int? = null,
    val user: String,
    /** A private key file on this machine; none, or blank, to sign in with the ssh-agent. */
    val identityFile: String? = null,
    val primary: Boolean = false,
)

private val namePattern = Regex("^[a-z0-9][a-z0-9-]{0,39}$")

private val hostPattern = Regex("^[A-Za-z0-9.:\\[\\]_-]{1,253}$")

private val userPattern = Regex("^[A-Za-z0-9_][A-Za-z0-9._-]{0,63}$")

private const val defaultSshPort = 22

private const val maxPort = 65535

private fun notFound() = HttpResponse.notFound(ApiError("There's no such server"))

private fun problemWith(settings: ServerSettings): String? =
    when {
      !namePattern.matches(settings.name) ->
          "A name is made of lowercase letters, digits and `-`, like `work-a`"
      !hostPattern.matches(settings.host.trim()) -> "The host isn't a host name or an address"
      settings.port != null && settings.port !in 1..maxPort -> "The port is from 1 to $maxPort"
      !userPattern.matches(settings.user.trim()) -> "The user isn't a user name"
      else -> null
    }

/**
 * The remote servers the agent works on: setting them up, and Saphire's connection to each, which
 * the user can open (touching their hardware key, if the ssh-agent asks) and close.
 *
 * Opening a connection takes a while, and goes through several steps, so it's started here and
 * followed with [events], which tells of every change to the servers as it happens.
 */
@Controller("/api/servers")
@ExecuteOn(TaskExecutors.BLOCKING)
class ServerController(
    private val store: ServerStore,
    private val connections: Connections,
    private val feed: ServerFeed,
    /** How often [events] pings, so the page knows the backend is there. */
    private val pingInterval: Duration,
) {
  @Get fun list(): List<ServerView> = feed.servers()

  /**
   * All the servers, as server-sent events: as they are now, then again each time they change. A
   * `ping` comes between, every few seconds, so the page notices a backend that went away even
   * through a proxy that keeps its side of the stream open.
   */
  @Get("/events", produces = [MediaType.TEXT_EVENT_STREAM])
  fun events(): Publisher<Event<*>> =
      Flux.merge(
          feed.updates().map { Event.of(it) },
          // With data, as the browser drops an event that has none
          Flux.interval(pingInterval).map { Event.of(System.currentTimeMillis()).name("ping") },
      )

  @Post
  fun add(@Body settings: ServerSettings): HttpResponse<*> {
    problemWith(settings)?.let {
      return HttpResponse.badRequest(ApiError(it))
    }
    val server =
        RemoteServer(
            name = settings.name,
            host = settings.host.trim(),
            port = settings.port ?: defaultSshPort,
            user = settings.user.trim(),
            identityFile = settings.identityFile?.trim()?.ifEmpty { null },
            primary = settings.primary,
        )
    return if (store.add(server)) {
      feed.changed()
      HttpResponse.created(view(settings.name))
    } else {
      HttpResponse.status<ApiError>(HttpStatus.CONFLICT)
          .body(ApiError("There's a server named `${settings.name}` already"))
    }
  }

  /** Changes where a server is, or how Saphire signs in to it; its connection is closed. */
  @Put("/{name}")
  fun update(name: String, @Body settings: ServerSettings): HttpResponse<*> {
    problemWith(settings.copy(name = name))?.let {
      return HttpResponse.badRequest(ApiError(it))
    }
    if (
        !store.update(
            name,
            settings.host.trim(),
            settings.port ?: defaultSshPort,
            settings.user.trim(),
            settings.identityFile?.trim()?.ifEmpty { null },
        )
    ) {
      return notFound()
    }
    if (settings.primary) store.makePrimary(name)
    connections.disconnect(name)
    feed.changed()
    return HttpResponse.ok(view(name))
  }

  @Post("/{name}/primary")
  fun makePrimary(name: String): HttpResponse<*> {
    if (!store.makePrimary(name)) return notFound()
    feed.changed()
    return HttpResponse.ok(view(name))
  }

  @Delete("/{name}")
  fun delete(name: String): HttpResponse<*> {
    if (!store.delete(name)) return notFound()
    connections.disconnect(name)
    feed.changed()
    return HttpResponse.noContent<Any>()
  }

  /**
   * Starts connecting to the server, and answers at once: [events] tells how it goes, and why it
   * failed if it did.
   */
  @Post("/{name}/connect")
  fun connect(name: String): HttpResponse<*> {
    if (store.server(name) == null) return notFound()
    connections.connectInBackground(name)
    return HttpResponse.accepted<ServerView>().body(view(name))
  }

  /** Closes the connection to the server, or stops it being opened. */
  @Post("/{name}/disconnect")
  fun disconnect(name: String): HttpResponse<*> {
    if (store.server(name) == null) return notFound()
    connections.disconnect(name)
    return HttpResponse.ok(view(name))
  }

  /** Forgets the server's host key, so the next one it shows is kept, e.g. after a reinstall. */
  @Delete("/{name}/host-key")
  fun forgetHostKey(name: String): HttpResponse<*> {
    if (!store.forgetHostKey(name)) return notFound()
    connections.disconnect(name)
    feed.changed()
    return HttpResponse.ok(view(name))
  }

  private fun view(name: String) = checkNotNull(feed.view(name))
}
