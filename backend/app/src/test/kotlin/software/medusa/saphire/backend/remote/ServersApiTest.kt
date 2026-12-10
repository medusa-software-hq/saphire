package software.medusa.saphire.backend.remote

import io.micronaut.core.type.Argument
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.exceptions.HttpClientResponseException
import java.net.URI
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.TestInstance
import software.medusa.saphire.backend.SaphireStarter
import software.medusa.saphire.backend.agent.LlmSettings
import software.medusa.saphire.backend.api.ServerView

/** Setting up servers through Saphire's API, and connecting to one in a container. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ServersApiTest {
  private val key = TestKey()
  private val server = TestServer(key)

  private val saphire =
      SaphireStarter.start(
          0,
          Files.createTempDirectory("saphire-test").resolve("saphire.db"),
          LlmSettings(apiKey = { null }),
          ssh = SshSettings(agentSocket = { null }),
      )

  private val client = HttpClient.create(URI.create("http://localhost:${saphire.port}").toURL())

  private val blocking
    get() = client.toBlocking()

  @AfterAll
  fun stop() {
    client.close()
    saphire.close()
    server.close()
  }

  private fun list() =
      blocking.retrieve(
          HttpRequest.GET<Any>("/api/servers"),
          Argument.listOf(ServerView::class.java),
      )

  private fun add(name: String, primary: Boolean = false) =
      blocking.retrieve(
          HttpRequest.POST(
              "/api/servers",
              mapOf(
                  "name" to name,
                  "host" to server.host,
                  "port" to server.port,
                  "user" to testUser,
                  "identityFile" to key.file.toString(),
                  "primary" to primary,
              ),
          ),
          ServerView::class.java,
      )

  @Test
  fun `sets up servers, one of them the primary, and connects to one`() {
    assertEquals(true, add("work-a").server.primary)
    assertEquals(false, add("work-b").server.primary)
    add("work-c", primary = true)
    assertEquals(listOf("work-c"), list().filter { it.server.primary }.map { it.server.name })

    val conflict = assertFailsWith<HttpClientResponseException> { add("work-a") }
    assertEquals(HttpStatus.CONFLICT, conflict.status)
    val bad = assertFailsWith<HttpClientResponseException> { add("Work A") }
    assertEquals(HttpStatus.BAD_REQUEST, bad.status)

    val connected =
        blocking.retrieve(
            HttpRequest.POST("/api/servers/work-a/connect", ""),
            ServerView::class.java,
        )
    assertEquals(ConnectionState.Status.CONNECTED, connected.connection.status)
    assertNotNull(connected.server.hostKey)

    val disconnected =
        blocking.retrieve(
            HttpRequest.POST("/api/servers/work-a/disconnect", ""),
            ServerView::class.java,
        )
    assertEquals(ConnectionState.Status.DISCONNECTED, disconnected.connection.status)

    blocking.exchange<Any, Any>(HttpRequest.DELETE("/api/servers/work-b"))
    assertEquals(listOf("work-c", "work-a"), list().map { it.server.name })
  }
}
