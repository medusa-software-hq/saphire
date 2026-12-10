package software.medusa.saphire.backend.agent

import software.medusa.saphire.backend.storage.ServerStore

/** A JSON schema of an object with [properties], of which [required] must be given. */
fun objectOf(vararg properties: Pair<String, Map<String, Any>>, required: List<String>) =
    mapOf(
        "type" to "object",
        "properties" to properties.toMap(),
        "required" to required,
        "additionalProperties" to false,
    )

fun stringProperty(description: String): Map<String, Any> =
    mapOf("type" to "string", "description" to description)

fun integerProperty(description: String): Map<String, Any> =
    mapOf("type" to "integer", "description" to description)

fun booleanProperty(description: String): Map<String, Any> =
    mapOf("type" to "boolean", "description" to description)

/** The remote servers, as tools name them. */
class ServerChoice(private val store: ServerStore) {
  fun isEmpty(): Boolean = store.servers().isEmpty()

  /** The servers' names, as a list in a tool's description, the primary marked. */
  fun names(): String =
      store.servers().joinToString(", ") {
        if (it.primary) "`${it.name}` (primary)" else "`${it.name}`"
      }

  /** A property naming one of the servers there are now. */
  fun property(description: String): Map<String, Any> =
      mapOf(
          "type" to "string",
          "enum" to store.servers().map { it.name },
          "description" to description,
      )

  /** The server argument [name] names; fails if there's no such server. */
  fun of(arguments: Arguments, name: String = "server"): String {
    val server = arguments.string(name)
    if (store.server(server) == null) {
      val servers = store.servers()
      if (servers.isEmpty()) throw ToolException("There are no servers")
      throw ToolException(
          "There's no server `$server`; there are " + servers.joinToString(", ") { "`${it.name}`" }
      )
    }
    return server
  }
}
