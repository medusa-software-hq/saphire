package software.medusa.saphire.backend.agent

import io.micronaut.core.type.Argument
import io.micronaut.serde.ObjectMapper
import java.io.IOException
import java.util.UUID
import software.medusa.saphire.backend.storage.FileStore
import software.medusa.saphire.backend.storage.ToolCall

/** The longest file the agent may write. */
private const val maxFileLength = 100_000

private const val maxFiles = 100

private const val maxPathLength = 200

private val pathPattern = Regex("^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$")

private fun stringProperty(description: String) =
    mapOf("type" to "string", "description" to description)

private fun parameters(vararg properties: Pair<String, Map<String, String>>) =
    mapOf(
        "type" to "object",
        "properties" to properties.toMap(),
        "required" to properties.map { it.first },
        "additionalProperties" to false,
    )

private val pathProperty = "path" to stringProperty("The file's path, like `notes/todo.md`")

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
 * What the agent can do besides answering: keep files of its own, one set for each conversation,
 * calculate, and work on the remote servers, if there are [remote] tools.
 */
class Tools(
    private val fileStore: FileStore,
    private val remote: RemoteTools? = null,
    private val objectMapper: ObjectMapper = ObjectMapper.getDefault(),
) {
  /**
   * The tools, as the model is told of them in conversation [conversationId]; the remote ones name
   * the servers there are now.
   */
  fun definitions(conversationId: UUID): List<ToolDefinition> =
      localDefinitions + remote?.definitions(conversationId).orEmpty()

  private val localDefinitions =
      listOf(
          ToolDefinition(
              ToolFunction(
                  "list_files",
                  "Lists the files kept for this conversation, with their sizes.",
                  parameters(),
              )
          ),
          ToolDefinition(
              ToolFunction(
                  "read_file",
                  "Reads a file kept for this conversation.",
                  parameters(pathProperty),
              )
          ),
          ToolDefinition(
              ToolFunction(
                  "write_file",
                  "Writes a file kept for this conversation, replacing it if it exists. " +
                      "The user sees the conversation's files beside it.",
                  parameters(pathProperty, "content" to stringProperty("The file's whole content")),
              )
          ),
          ToolDefinition(
              ToolFunction(
                  "delete_file",
                  "Deletes a file kept for this conversation.",
                  parameters(pathProperty),
              )
          ),
          ToolDefinition(
              ToolFunction(
                  "calculate",
                  "Evaluates an arithmetic expression exactly as written, with + - * / % ^ " +
                      "and parentheses, e.g. `(1.5 + 2) * 3 ^ 2`.",
                  parameters("expression" to stringProperty("The expression")),
              )
          ),
      )

  /**
   * Runs a call of a tool, answering with what the model is told back. A tool that runs long stops
   * when [cancellation] is cancelled.
   */
  fun call(
      conversationId: UUID,
      call: ToolCall,
      cancellation: Cancellation = Cancellation(),
  ): String =
      try {
        val arguments = argumentsOf(call)
        when (call.function.name) {
          "list_files" -> listFiles(conversationId)
          "read_file" -> readFile(conversationId, pathIn(arguments))
          "write_file" -> writeFile(conversationId, pathIn(arguments), arguments.string("content"))
          "delete_file" -> deleteFile(conversationId, pathIn(arguments))
          "calculate" -> Calculator.evaluate(arguments.string("expression"))
          else ->
              remote?.call(call.function.name, arguments, cancellation)
                  ?: throw ToolException("There's no tool named `${call.function.name}`")
        }
      } catch (exception: ToolException) {
        "Error: ${exception.message}"
      }

  private fun listFiles(conversationId: UUID): String {
    val files = fileStore.files(conversationId)
    if (files.isEmpty()) return "There are no files."
    return files.joinToString("\n") { "${it.path} (${it.content.length} characters)" }
  }

  private fun readFile(conversationId: UUID, path: String): String =
      fileStore.read(conversationId, path) ?: throw ToolException("There's no file `$path`")

  private fun writeFile(conversationId: UUID, path: String, content: String): String {
    if (content.length > maxFileLength) {
      throw ToolException("A file may have at most $maxFileLength characters")
    }
    val files = fileStore.files(conversationId)
    if (files.none { it.path == path } && files.size >= maxFiles) {
      throw ToolException("There may be at most $maxFiles files")
    }
    fileStore.write(conversationId, path, content)
    return "Wrote `$path`."
  }

  private fun deleteFile(conversationId: UUID, path: String): String {
    if (!fileStore.delete(conversationId, path)) throw ToolException("There's no file `$path`")
    return "Deleted `$path`."
  }

  private fun argumentsOf(call: ToolCall): Arguments =
      try {
        Arguments(objectMapper.readValue(call.function.arguments, argumentsType) ?: emptyMap())
      } catch (_: IOException) {
        throw ToolException("The arguments aren't a JSON object")
      }

  private fun pathIn(arguments: Arguments): String {
    val path = arguments.string("path").trim().removePrefix("/")
    if (path.length > maxPathLength || !pathMatches(path)) {
      throw ToolException(
          "A path is made of names of letters, digits, `.`, `_` and `-`, separated by `/`"
      )
    }
    return path
  }

  private fun pathMatches(path: String) =
      pathPattern.matches(path) && path.split("/").none { it == "." || it == ".." }
}
