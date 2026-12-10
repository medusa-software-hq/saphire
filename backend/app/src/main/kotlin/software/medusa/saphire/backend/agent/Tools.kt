package software.medusa.saphire.backend.agent

import io.micronaut.core.type.Argument
import io.micronaut.serde.ObjectMapper
import java.io.IOException
import java.util.UUID
import software.medusa.saphire.backend.storage.ToolCall

private val argumentsType = Argument.mapOf(String::class.java, Any::class.java)

/** A tool was called wrongly, or failed; the model is told why, so it can call it again. */
class ToolException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** The arguments the model called a tool with. */
class Arguments(private val values: Map<String, Any?>) {
  fun string(name: String): String =
      values[name] as? String ?: throw ToolException("`$name` must be a string")

  /** A whole number, if it's given. */
  fun long(name: String): Long? =
      when (val value = values[name]) {
        null -> null
        is Number ->
            value.toLong().takeIf { it.toDouble() == value.toDouble() }
                ?: throw ToolException("`$name` must be a whole number")
        else -> throw ToolException("`$name` must be a number")
      }
}

/**
 * What the agent can do besides answering: work on the remote servers, with the [remote] tools.
 * With no servers set up, it has no tools.
 */
class Tools(
    private val remote: RemoteTools,
    private val objectMapper: ObjectMapper = ObjectMapper.getDefault(),
) {
  /**
   * The tools, as the model is told of them in conversation [conversationId]; they name the servers
   * there are now.
   */
  fun definitions(conversationId: UUID): List<ToolDefinition> = remote.definitions(conversationId)

  /**
   * Runs a call of a tool, answering with what the model is told back. A tool that runs long stops
   * when [cancellation] is cancelled.
   */
  fun call(call: ToolCall, cancellation: Cancellation = Cancellation()): String =
      try {
        remote.call(call.function.name, argumentsOf(call), cancellation)
            ?: throw ToolException("There's no tool named `${call.function.name}`")
      } catch (exception: ToolException) {
        "Error: ${exception.message}"
      }

  private fun argumentsOf(call: ToolCall): Arguments =
      try {
        Arguments(objectMapper.readValue(call.function.arguments, argumentsType) ?: emptyMap())
      } catch (_: IOException) {
        throw ToolException("The arguments aren't a JSON object")
      }
}
