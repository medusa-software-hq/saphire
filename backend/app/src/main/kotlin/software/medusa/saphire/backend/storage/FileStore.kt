package software.medusa.saphire.backend.storage

import io.micronaut.serde.annotation.Serdeable
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/** A file the agent keeps for a conversation. */
@Serdeable data class AgentFile(val path: String, val content: String)

/** Keeps the agent's files, one set for each conversation. */
class FileStore(private val dataSource: DataSource) {
  fun files(conversationId: UUID): List<AgentFile> =
      dataSource.connection.use { files(it, conversationId) }

  fun files(connection: Connection, conversationId: UUID): List<AgentFile> =
      connection.query(
          "SELECT path, content FROM files WHERE conversation_id = ? ORDER BY path",
          conversationId,
      ) {
        AgentFile(it.getString("path"), it.getString("content"))
      }

  fun read(conversationId: UUID, path: String): String? =
      dataSource.connection.use { connection ->
        connection
            .query(
                "SELECT content FROM files WHERE conversation_id = ? AND path = ?",
                conversationId,
                path,
            ) {
              it.getString(1)
            }
            .singleOrNull()
      }

  fun write(conversationId: UUID, path: String, content: String) {
    dataSource.connection.use { connection ->
      connection.update(
          """
          INSERT INTO files (conversation_id, path, content) VALUES (?, ?, ?)
          ON CONFLICT (conversation_id, path)
          DO UPDATE SET content = excluded.content, updated_at = $nowMillis
          """,
          conversationId,
          path,
          content,
      )
    }
  }

  fun delete(conversationId: UUID, path: String): Boolean =
      dataSource.connection.use { connection ->
        connection.update(
            "DELETE FROM files WHERE conversation_id = ? AND path = ?",
            conversationId,
            path,
        ) > 0
      }
}
