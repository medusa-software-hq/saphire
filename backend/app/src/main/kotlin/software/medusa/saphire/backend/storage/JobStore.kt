package software.medusa.saphire.backend.storage

import java.util.UUID
import javax.sql.DataSource

/** A job the runner took, to answer a conversation. */
data class TakenJob(val id: Long, val conversationId: UUID, val attempts: Int)

/**
 * The jobs as the runner sees them: it takes a queued one, and saves the agent's steps only while
 * the job is still running, so the steps of a job that was stopped aren't written.
 */
class JobStore(
    private val dataSource: DataSource,
    private val messageRows: MessageRows = MessageRows(),
) {
  /**
   * Gives back the jobs that were running as Saphire last stopped, to be taken again and carried on
   * from their last saved step.
   */
  fun requeueInterrupted(): Int =
      dataSource.connection.use { connection ->
        connection.update(
            """
            UPDATE jobs SET state = 'queued', partial = NULL, updated_at = $nowMillis
            WHERE state = 'running'
            """
        )
      }

  /** Takes the oldest queued job, counting an attempt. */
  fun take(): TakenJob? =
      dataSource.connection.use { connection ->
        connection
            .query(
                """
                UPDATE jobs SET state = 'running', attempts = attempts + 1, updated_at = $nowMillis
                WHERE id = (SELECT id FROM jobs WHERE state = 'queued' ORDER BY id LIMIT 1)
                RETURNING id, conversation_id, attempts
                """
            ) {
              TakenJob(it.getLong("id"), it.getUuid("conversation_id"), it.getInt("attempts"))
            }
            .singleOrNull()
      }

  fun messages(job: TakenJob): List<ChatMessage> =
      dataSource.connection.use { messageRows.of(it, job.conversationId) }

  /** Saves what the agent said or a tool answered, if the job is still running. */
  fun append(job: TakenJob, message: ChatMessage): Boolean = dataSource.transaction { connection ->
    val running =
        connection.update(
            """
                UPDATE jobs SET partial = NULL, updated_at = $nowMillis
                WHERE id = ? AND state = 'running'
                """,
            job.id,
        ) > 0
    if (running) messageRows.insert(connection, job.conversationId, message)
    running
  }

  /** Saves the answer as it's being written, if the job is still running. */
  fun setPartial(job: TakenJob, partial: String): Boolean =
      dataSource.connection.use { connection ->
        connection.update(
            """
            UPDATE jobs SET partial = ?, updated_at = $nowMillis
            WHERE id = ? AND state = 'running'
            """,
            partial,
            job.id,
        ) > 0
      }

  /** Ends a running job, as `done` or `failed`. */
  fun finish(job: TakenJob, state: String, error: String? = null) {
    dataSource.connection.use { connection ->
      connection.update(
          """
          UPDATE jobs SET state = ?, error = ?, partial = NULL, updated_at = $nowMillis
          WHERE id = ? AND state = 'running'
          """,
          state,
          error,
          job.id,
      )
    }
  }

  /** Gives a job back to be taken again, as Saphire stops, not counting the attempt. */
  fun release(job: TakenJob) {
    dataSource.connection.use { connection ->
      connection.update(
          """
          UPDATE jobs SET state = 'queued', partial = NULL, attempts = attempts - 1,
            updated_at = $nowMillis
          WHERE id = ? AND state = 'running'
          """,
          job.id,
      )
    }
  }
}
