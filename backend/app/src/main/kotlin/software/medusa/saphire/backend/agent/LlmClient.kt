package software.medusa.saphire.backend.agent

import com.fasterxml.jackson.annotation.JsonProperty
import io.micronaut.serde.ObjectMapper
import io.micronaut.serde.annotation.Serdeable
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import software.medusa.saphire.backend.storage.ChatMessage
import software.medusa.saphire.backend.storage.ToolCall
import software.medusa.saphire.backend.storage.ToolCallFunction

@Serdeable
data class ToolFunction(
    val name: String,
    val description: String,
    val parameters: Map<String, Any>,
)

/** A tool the model may call, described for it. */
@Serdeable data class ToolDefinition(val function: ToolFunction, val type: String = "function")

@Serdeable
data class ChatCompletionRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val stream: Boolean,
    val tools: List<ToolDefinition>?,
)

@Serdeable data class ToolCallFunctionDelta(val name: String?, val arguments: String?)

/** A piece of a tool call: its first piece names it, the following ones add to its arguments. */
@Serdeable
data class ToolCallDelta(val index: Int?, val id: String?, val function: ToolCallFunctionDelta?)

@Serdeable
data class ChatCompletionDelta(
    val content: String?,
    @param:JsonProperty("tool_calls") val toolCalls: List<ToolCallDelta>?,
)

@Serdeable data class ChatCompletionChunkChoice(val delta: ChatCompletionDelta?)

@Serdeable data class ChatCompletionError(val message: String?)

/** One server-sent event of a streamed completion: a piece of the answer, or an error. */
@Serdeable
data class ChatCompletionChunk(
    val choices: List<ChatCompletionChunkChoice>?,
    val error: ChatCompletionError?,
)

/** No API key is configured to ask with. */
class LlmNotConfiguredException : RuntimeException("No API key is configured")

/** The API didn't answer as expected. */
class LlmFailedException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/** What the model said in one turn: text, calls of tools, or both. */
data class Completion(val content: String, val toolCalls: List<ToolCall>) {
  val message
    get() = ChatMessage("assistant", content.ifEmpty { null }, toolCalls.ifEmpty { null })
}

private const val okStatus = 200

/** How much of a failed answer's body to log. */
private const val loggedBodyLength = 500

/** How long the model may think before it starts answering. */
private val requestTimeout = Duration.ofMinutes(2)

private const val dataPrefix = "data:"

private const val doneData = "[DONE]"

/** Asks the configured model through its chat completions API. */
class LlmClient(
    private val settings: LlmSettings,
    private val objectMapper: ObjectMapper = ObjectMapper.getDefault(),
) {
  private val httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

  /**
   * Continues a conversation after the configured system prompt, letting the model call [tools].
   * Streams the answer, passing each piece of its text to [onText] as it's written, and returns the
   * whole answer. [cancellation] stops it, by closing the stream being read.
   */
  fun complete(
      conversation: List<ChatMessage>,
      tools: List<ToolDefinition>,
      cancellation: Cancellation,
      onText: (String) -> Unit,
  ): Completion {
    val apiKey = apiKey() ?: throw LlmNotConfiguredException()

    val messages =
        listOfNotNull(
            settings.systemPrompt.takeIf { it.isNotBlank() }?.let { ChatMessage("system", it) }
        ) + conversation

    val body =
        objectMapper.writeValueAsBytes(
            ChatCompletionRequest(
                settings.model,
                messages,
                stream = true,
                tools = tools.ifEmpty { null },
            )
        )

    val request =
        HttpRequest.newBuilder(URI.create("${settings.baseUrl.trimEnd('/')}/chat/completions"))
            .timeout(requestTimeout)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build()

    val response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream())

    return cancellation.closingOnCancel(response.body()) { responseBody ->
      if (response.statusCode() != okStatus) {
        val text = responseBody.readNBytes(loggedBodyLength).decodeToString()
        throw LlmFailedException("The API answered ${response.statusCode()}: $text")
      }

      val answer = AnswerBuilder()

      responseBody
          .bufferedReader()
          .lineSequence()
          .map { it.trim() }
          // Other lines are blank separators, or comments to keep the connection open
          .filter { it.startsWith(dataPrefix) }
          .map { it.removePrefix(dataPrefix).trim() }
          .takeWhile { it != doneData }
          .forEach { data ->
            val delta = deltaOf(data) ?: return@forEach
            delta.content
                ?.takeIf { it.isNotEmpty() }
                ?.let {
                  answer.text.append(it)
                  onText(it)
                }
            delta.toolCalls?.forEach { answer.add(it) }
          }

      answer.build()
    }
  }

  private fun deltaOf(data: String): ChatCompletionDelta? {
    val chunk =
        try {
          objectMapper.readValue(data, ChatCompletionChunk::class.java)
        } catch (exception: IOException) {
          throw LlmFailedException("The API sent an unreadable event", exception)
        }

    chunk?.error?.let { throw LlmFailedException("The API failed mid-answer: ${it.message}") }

    return chunk?.choices?.firstOrNull()?.delta
  }

  private fun apiKey(): String? = settings.apiKey()?.trim()?.takeIf { it.isNotBlank() }
}

/** Puts an answer together from its streamed pieces. */
private class AnswerBuilder {
  val text = StringBuilder()

  private class PartialCall(var id: String = "", var name: String = "") {
    val arguments = StringBuilder()
  }

  private val calls = sortedMapOf<Int, PartialCall>()

  fun add(delta: ToolCallDelta) {
    val call = calls.getOrPut(delta.index ?: calls.size) { PartialCall() }
    delta.id?.let { call.id = it }
    delta.function?.name?.let { call.name += it }
    delta.function?.arguments?.let { call.arguments.append(it) }
  }

  fun build(): Completion {
    val toolCalls =
        calls.values.map { call ->
          if (call.id.isEmpty() || call.name.isEmpty()) {
            throw LlmFailedException("The API sent a tool call without its ID or name")
          }
          ToolCall(call.id, ToolCallFunction(call.name, call.arguments.toString().ifBlank { "{}" }))
        }

    return Completion(text.toString(), toolCalls)
  }
}
