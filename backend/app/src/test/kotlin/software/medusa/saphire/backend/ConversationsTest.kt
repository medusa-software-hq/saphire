package software.medusa.saphire.backend

import io.micronaut.core.type.Argument
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.exceptions.HttpClientResponseException
import java.net.URI
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.TestInstance
import software.medusa.saphire.backend.agent.FakeLlm
import software.medusa.saphire.backend.agent.LlmSettings
import software.medusa.saphire.backend.agent.textAnswer
import software.medusa.saphire.backend.agent.toolCallAnswer
import software.medusa.saphire.backend.api.Created
import software.medusa.saphire.backend.storage.AgentFile
import software.medusa.saphire.backend.storage.ChatMessage
import software.medusa.saphire.backend.storage.ConversationSummary
import software.medusa.saphire.backend.storage.ConversationView
import software.medusa.saphire.backend.storage.ToolCall
import software.medusa.saphire.backend.storage.ToolCallFunction

/** Saphire, on a database of its own, asking a model that stands in for the real one. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConversationsTest {
  private val llm = FakeLlm()

  private val databasePath = Files.createTempDirectory("saphire-test").resolve("saphire.db")

  private val llmSettings =
      LlmSettings(
          apiKey = { "test-key" },
          baseUrl = llm.baseUrl,
          model = "test/model",
          systemPrompt = "Be brief.",
      )

  private var saphire = SaphireStarter.start(0, databasePath, llmSettings)

  private var client = clientOf(saphire)

  private fun clientOf(saphire: SaphireHandle) =
      HttpClient.create(URI.create("http://localhost:${saphire.port}").toURL())

  @AfterAll
  fun stop() {
    client.close()
    saphire.close()
    llm.close()
  }

  @AfterTest fun reset() = llm.reset()

  private val blocking
    get() = client.toBlocking()

  private fun start(content: String): UUID =
      blocking
          .retrieve(
              HttpRequest.POST("/api/conversations", mapOf("content" to content)),
              Created::class.java,
          )
          .id

  private fun get(id: UUID): ConversationView =
      blocking.retrieve("/api/conversations/$id", ConversationView::class.java)

  /** Reads the conversation until its answer is no longer being written. */
  private fun awaitAnswer(id: UUID): ConversationView {
    repeat(200) {
      val conversation = get(id)
      if (conversation.job?.state !in setOf("queued", "running")) return conversation
      Thread.sleep(50)
    }
    fail("The answer took too long")
  }

  private fun awaitRequest() {
    repeat(200) {
      if (llm.requests.isNotEmpty()) return
      Thread.sleep(10)
    }
    fail("The model was never asked")
  }

  @Test
  fun `answers a conversation`() {
    llm.answers += textAnswer("Fo", "ur")

    val id = start("2 + 2?\nThanks")
    val conversation = awaitAnswer(id)

    assertEquals("2 + 2?", conversation.title)
    assertEquals("done", conversation.job?.state)
    assertEquals(
        listOf(ChatMessage("user", "2 + 2?\nThanks"), ChatMessage("assistant", "Four")),
        conversation.messages,
    )

    val request = llm.requests.single()
    assertContains(request, "\"model\":\"test/model\"")
    assertContains(request, """"name":"write_file"""")
    assertContains(
        request,
        """[{"role":"system","content":"Be brief."},{"role":"user","content":"2 + 2?\nThanks"}]""",
    )

    val summaries =
        blocking.retrieve(
            HttpRequest.GET<Any>("/api/conversations"),
            Argument.listOf(ConversationSummary::class.java),
        )
    assertTrue(summaries.any { it.id == id && !it.busy })
  }

  @Test
  fun `runs the tools the model calls, then asks it again`() {
    llm.answers += toolCallAnswer("call-1", "write_file", """{"path":"a.txt","content":"Hi"}""")
    llm.answers += toolCallAnswer("call-2", "calculate", """{"expression":"0.1 + 0.2"}""")
    llm.answers += textAnswer("Done")

    val conversation = awaitAnswer(start("Write a file"))

    assertEquals("done", conversation.job?.state)
    assertEquals(listOf(AgentFile("a.txt", "Hi")), conversation.files)
    assertEquals(
        listOf(
            ChatMessage("user", "Write a file"),
            ChatMessage(
                "assistant",
                null,
                listOf(
                    ToolCall(
                        "call-1",
                        ToolCallFunction("write_file", """{"path":"a.txt","content":"Hi"}"""),
                    )
                ),
            ),
            ChatMessage("tool", "Wrote `a.txt`.", toolCallId = "call-1"),
            ChatMessage(
                "assistant",
                null,
                listOf(
                    ToolCall(
                        "call-2",
                        ToolCallFunction("calculate", """{"expression":"0.1 + 0.2"}"""),
                    )
                ),
            ),
            ChatMessage("tool", "0.3", toolCallId = "call-2"),
            ChatMessage("assistant", "Done"),
        ),
        conversation.messages,
    )

    // The model is shown what the tools answered
    assertContains(
        llm.requests.last(),
        """{"role":"tool","content":"0.3","tool_call_id":"call-2"}""",
    )
  }

  @Test
  fun `continues a conversation`() {
    llm.answers += textAnswer("Four")
    val id = start("2 + 2?")
    awaitAnswer(id)

    llm.answers += textAnswer("Six")
    blocking.exchange<Any, Any>(
        HttpRequest.POST("/api/conversations/$id/messages", mapOf("content" to "And 3 + 3?"))
    )

    assertEquals(
        listOf("2 + 2?", "Four", "And 3 + 3?", "Six"),
        awaitAnswer(id).messages.map { it.content },
    )
  }

  @Test
  fun `refuses a message while the conversation is being answered, and stops answering`() {
    llm.gate = CountDownLatch(1)
    val id = start("2 + 2?")

    val exception =
        assertFailsWith<HttpClientResponseException> {
          blocking.exchange<Any, Any>(
              HttpRequest.POST("/api/conversations/$id/messages", mapOf("content" to "Hi"))
          )
        }
    assertEquals(HttpStatus.CONFLICT, exception.status)

    blocking.exchange<Any, Any>(HttpRequest.POST("/api/conversations/$id/cancel", ""))
    llm.gate.countDown()

    val conversation = awaitAnswer(id)
    assertEquals("cancelled", conversation.job?.state)
    assertEquals(listOf("2 + 2?"), conversation.messages.map { it.content })
  }

  @Test
  fun `tells when the model fails, and tries again`() {
    llm.status = 500
    val id = start("2 + 2?")

    val failed = awaitAnswer(id)
    assertEquals("failed", failed.job?.state)
    assertEquals("Asking the model failed", failed.job?.error)

    llm.status = 200
    llm.answers += textAnswer("Four")
    blocking.exchange<Any, Any>(HttpRequest.POST("/api/conversations/$id/retry", ""))

    assertEquals(listOf("2 + 2?", "Four"), awaitAnswer(id).messages.map { it.content })
  }

  @Test
  fun `deletes a conversation`() {
    llm.answers += textAnswer("Four")
    val id = start("2 + 2?")
    awaitAnswer(id)

    blocking.exchange<Any, Any>(HttpRequest.DELETE<Any>("/api/conversations/$id"))

    val exception = assertFailsWith<HttpClientResponseException> { get(id) }
    assertEquals(HttpStatus.NOT_FOUND, exception.status)
  }

  @Test
  fun `refuses an empty message`() {
    val exception =
        assertFailsWith<HttpClientResponseException> {
          blocking.exchange<Any, Any>(
              HttpRequest.POST("/api/conversations", mapOf("content" to " "))
          )
        }

    assertEquals(HttpStatus.BAD_REQUEST, exception.status)
    assertNotNull(exception.response)
  }

  @Test
  fun `carries on with an answer cut short as Saphire stopped`() {
    val gate = CountDownLatch(1)
    llm.gate = gate
    val id = start("2 + 2?")
    awaitRequest()

    client.close()
    saphire.close()

    // The stopped answer's request may take one of the answers as it's let through
    llm.gate = CountDownLatch(0)
    llm.answers += textAnswer("Four")
    llm.answers += textAnswer("Four")
    gate.countDown()

    saphire = SaphireStarter.start(0, databasePath, llmSettings)
    client = clientOf(saphire)

    val conversation = awaitAnswer(id)
    assertEquals("done", conversation.job?.state)
    assertEquals(listOf("2 + 2?", "Four"), conversation.messages.map { it.content })
  }
}
