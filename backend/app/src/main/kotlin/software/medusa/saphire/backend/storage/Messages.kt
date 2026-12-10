package software.medusa.saphire.backend.storage

import com.fasterxml.jackson.annotation.JsonProperty
import io.micronaut.serde.annotation.Serdeable

@Serdeable data class ToolCallFunction(val name: String, val arguments: String)

/** The model's call of a tool, which a `tool` message with the same [id] answers. */
@Serdeable
data class ToolCall(val id: String, val function: ToolCallFunction, val type: String = "function")

/** A message of a conversation, in the shape of OpenAI's chat completions API. */
@Serdeable
data class ChatMessage(
    val role: String,
    val content: String?,
    @param:JsonProperty("tool_calls")
    @get:JsonProperty("tool_calls")
    val toolCalls: List<ToolCall>? = null,
    @param:JsonProperty("tool_call_id")
    @get:JsonProperty("tool_call_id")
    val toolCallId: String? = null,
)
