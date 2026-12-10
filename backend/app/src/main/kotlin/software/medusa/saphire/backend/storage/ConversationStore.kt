package software.medusa.saphire.backend.storage

import com.fasterxml.jackson.annotation.JsonInclude
import io.micronaut.core.type.Argument
import io.micronaut.serde.ObjectMapper
import io.micronaut.serde.annotation.Serdeable
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

@Serdeable
data class ConversationSummary(
    val id: UUID,
    val title: String,
    /** When it last changed, in milliseconds since the epoch. */
    val updatedAt: Long,
    /** Whether a job is answering it. */
    val busy: Boolean,
)

/** How the latest answer of a conversation is going. */
@Serdeable
data class JobView(
    /** `queued`, `running`, `done`, `failed` or `cancelled`. */
    val state: String,
    /** The answer being written, not saved as a message yet. */
    val partial: String?,
    val error: String?,
)

// With its lists even when they're empty
@Serdeable
@JsonInclude(JsonInclude.Include.ALWAYS)
data class ConversationView(
    val id: UUID,
    val title: String,
    val messages: List<ChatMessage>,
    val files: List<AgentFile>,
    val job: JobView?,
)

/** The states of a job being answered, which a conversation has one of at most. */
const val activeStates = "('queued', 'running')"

private val toolCallsType = Argument.listOf(ToolCall::class.java)

/** Reads and writes the messages of conversations, as the API takes them. */
class MessageRows(private val objectMapper: ObjectMapper = ObjectMapper.getDefault()) {
  fun insert(connection: Connection, conversationId: UUID, message: ChatMessage) {
    connection.update(
        """
        INSERT INTO messages (conversation_id, role, content, tool_calls, tool_call_id)
        VALUES (?, ?, ?, ?, ?)
        """,
        conversationId,
        message.role,
        message.content,
        message.toolCalls?.let { objectMapper.writeValueAsString(it) },
        message.toolCallId,
    )
    connection.update(
        "UPDATE conversations SET updated_at = $nowMillis WHERE id = ?",
        conversationId,
    )
  }

  fun of(connection: Connection, conversationId: UUID): List<ChatMessage> =
      connection.query(
          """
          SELECT role, content, tool_calls, tool_call_id FROM messages
          WHERE conversation_id = ? ORDER BY id
          """,
          conversationId,
      ) {
        ChatMessage(
            it.getString("role"),
            it.getString("content"),
            it.getString("tool_calls")?.let { json -> objectMapper.readValue(json, toolCallsType) },
            it.getString("tool_call_id"),
        )
      }
}

/** Keeps the conversations of the person using Saphire. */
class ConversationStore(
    private val dataSource: DataSource,
    private val messageRows: MessageRows = MessageRows(),
    private val fileStore: FileStore = FileStore(dataSource),
) {
  fun conversations(): List<ConversationSummary> =
      dataSource.connection.use { connection ->
        connection.query(
            """
            SELECT c.id, c.title, c.updated_at,
              EXISTS (SELECT 1 FROM jobs j WHERE j.conversation_id = c.id
                AND j.state IN $activeStates) AS busy
            FROM conversations c ORDER BY c.updated_at DESC, c.rowid DESC
            """
        ) {
          ConversationSummary(
              it.getUuid("id"),
              it.getString("title"),
              it.getLong("updated_at"),
              it.getBoolean("busy"),
          )
        }
      }

  fun conversation(id: UUID): ConversationView? =
      dataSource.connection.use { connection ->
        val title =
            connection
                .query("SELECT title FROM conversations WHERE id = ?", id) { it.getString(1) }
                .singleOrNull() ?: return null

        val job =
            connection
                .query(
                    """
                    SELECT state, partial, error FROM jobs WHERE conversation_id = ?
                    ORDER BY id DESC LIMIT 1
                    """,
                    id,
                ) {
                  JobView(it.getString("state"), it.getString("partial"), it.getString("error"))
                }
                .singleOrNull()

        ConversationView(
            id,
            title,
            messageRows.of(connection, id),
            fileStore.files(connection, id),
            job,
        )
      }

  /** Starts a conversation with the person's first message, and a job to answer it. */
  fun start(title: String, content: String): UUID = dataSource.transaction { connection ->
    val id = UUID.randomUUID()
    connection.update("INSERT INTO conversations (id, title) VALUES (?, ?)", id, title)
    messageRows.insert(connection, id, ChatMessage("user", content))
    queueJob(connection, id)
    id
  }

  /** What came of asking to answer a conversation. */
  enum class QueueResult {
    Queued,
    NotFound,
    Busy,
  }

  /** Adds the person's message to a conversation that isn't being answered, and a job to answer. */
  fun addMessage(id: UUID, content: String): QueueResult = queue(id, content)

  /** Queues a job to answer a conversation's latest message again, if it isn't being answered. */
  fun retry(id: UUID): QueueResult = queue(id, null)

  /** Marks the conversation's answer as stopped; the runner stops the agent writing it. */
  fun cancel(id: UUID): Boolean =
      dataSource.connection.use { connection ->
        connection.update(
            """
            UPDATE jobs SET state = 'cancelled', partial = NULL, updated_at = $nowMillis
            WHERE state IN $activeStates AND conversation_id = ?
            """,
            id,
        ) > 0
      }

  fun delete(id: UUID): Boolean =
      dataSource.connection.use { connection ->
        connection.update("DELETE FROM conversations WHERE id = ?", id) > 0
      }

  // The transaction holds the database's write lock from its start, so two messages at once can't
  // both find the conversation idle
  private fun queue(id: UUID, content: String?): QueueResult =
      dataSource.transaction { connection ->
        val found =
            connection.query("SELECT 1 FROM conversations WHERE id = ?", id) { true }.isNotEmpty()
        if (!found) return@transaction QueueResult.NotFound

        val busy =
            connection
                .query(
                    "SELECT 1 FROM jobs WHERE conversation_id = ? AND state IN $activeStates",
                    id,
                ) {
                  true
                }
                .isNotEmpty()
        if (busy) return@transaction QueueResult.Busy

        content?.let { messageRows.insert(connection, id, ChatMessage("user", it)) }
        queueJob(connection, id)
        QueueResult.Queued
      }

  private fun queueJob(connection: Connection, conversationId: UUID) {
    connection.update(
        "INSERT INTO jobs (conversation_id, state) VALUES (?, 'queued')",
        conversationId,
    )
  }
}
