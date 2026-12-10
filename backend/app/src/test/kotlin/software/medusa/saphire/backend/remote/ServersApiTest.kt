package software.medusa.saphire.backend.remote

import io.micronaut.core.type.Argument
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.http.client.sse.SseClient
import java.net.URI
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.TestInstance
import reactor.core.publisher.Flux
import software.medusa.saphire.backend.SaphireStarter
import software.medusa.saphire.backend.agent.LlmSettings
import software.medusa.saphire.backend.api.ServerRepos
import software.medusa.saphire.backend.api.ServerView
import software.medusa.saphire.backend.api.ServersSnapshot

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

  private val url = URI.create("http://localhost:${saphire.port}").toURL()

  private val client = HttpClient.create(url)

  private val events = SseClient.create(url)

  private val blocking
    get() = client.toBlocking()

  @AfterAll
  fun stop() {
    (events as? AutoCloseable)?.close()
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

  private fun connectionOf(name: String) =
      list().single { it.server.name == name }.connection.status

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

    // Followed as it connects, from the page's point of view
    val statuses =
        Flux.from(
                events.eventStream(
                    HttpRequest.GET<Any>("/api/servers/events"),
                    ServersSnapshot::class.java,
                )
            )
            .map { event -> event.data.servers.single { it.server.name == "work-a" } }
    val connected =
        statuses
            .doOnSubscribe {
              Thread.ofVirtual().start {
                val started =
                    client
                        .toBlocking()
                        .exchange<String, ServerView>(
                            HttpRequest.POST("/api/servers/work-a/connect", ""),
                            ServerView::class.java,
                        )
                assertEquals(HttpStatus.ACCEPTED, started.status)
              }
            }
            .filter { it.connection.status == ConnectionState.Status.CONNECTED }
            .blockFirst(java.time.Duration.ofSeconds(30))
    assertNotNull(connected?.server?.hostKey)

    // Only the connected server is listed; the others are left as they are, not connected
    server.run("mkdir -p ~/work/repos && git init -q ~/work/repos/app")
    val repos =
        blocking.retrieve(
            HttpRequest.GET<Any>("/api/repos"),
            Argument.listOf(ServerRepos::class.java),
        )
    assertEquals(listOf("work-c", "work-a", "work-b"), repos.map { it.server })
    val onA = repos.single { it.server == "work-a" }
    assertEquals(true, onA.connected)
    assertEquals(listOf("app"), onA.repos?.map { it.repo.name })
    val onC = repos.single { it.server == "work-c" }
    assertEquals(ServerRepos("work-c", connected = false), onC)
    assertEquals(ConnectionState.Status.DISCONNECTED, connectionOf("work-c"))

    val disconnected =
        blocking.retrieve(
            HttpRequest.POST("/api/servers/work-a/disconnect", ""),
            ServerView::class.java,
        )
    assertEquals(ConnectionState.Status.DISCONNECTED, disconnected.connection.status)

    blocking.exchange<Any, Any>(HttpRequest.DELETE("/api/servers/work-b"))
    assertEquals(listOf("work-c", "work-a"), list().map { it.server.name })
  }

  @Test
  fun `follows the servers as events, pinged between them`() {
    val quiet =
        SaphireStarter.start(
            0,
            Files.createTempDirectory("saphire-test").resolve("saphire.db"),
            LlmSettings(apiKey = { null }),
            ssh = SshSettings(agentSocket = { null }),
            pingInterval = java.time.Duration.ofMillis(200),
        )
    try {
      val lines =
          java.net.http.HttpClient.newHttpClient()
              .send(
                  java.net.http.HttpRequest.newBuilder(
                          URI.create("http://localhost:${quiet.port}/api/servers/events")
                      )
                      .build(),
                  java.net.http.HttpResponse.BodyHandlers.ofLines(),
              )
              .body()
              .iterator()
      val read = generateSequence { if (lines.hasNext()) lines.next() else null }.take(8).toList()

      // No servers is still a list, and a ping has data, as the browser drops events without
      assertEquals("data: {\"servers\":[]}", read[0])
      val ping = read.indexOf("event: ping")
      assertTrue(ping >= 0, "No ping in $read")
      assertTrue(read[ping + 1].startsWith("data: "), "A ping without data in $read")
    } finally {
      quiet.close()
    }
  }
}
