package software.medusa.saphire.backend.api

import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Delete
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Post
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.serde.annotation.Serdeable
import java.util.UUID
import software.medusa.saphire.backend.agent.Runner
import software.medusa.saphire.backend.remote.Workspaces
import software.medusa.saphire.backend.storage.ConversationStore
import software.medusa.saphire.backend.storage.ConversationSummary

@Serdeable data class NewMessage(val content: String)

@Serdeable data class Created(val id: UUID)

@Serdeable data class ApiError(val error: String)

/** Keeps a message within what the model reads. */
private const val maxMessageLength = 100_000

private const val titleLength = 60

/** A conversation named after its first message's first line. */
private fun titleOf(content: String): String {
  val firstLine = content.trim().lineSequence().first()
  return if (firstLine.length > titleLength) "${firstLine.take(titleLength)}…" else firstLine
}

/**
 * The conversations with the agent. Sending a message queues a job, which the runner answers; the
 * browser reads the conversation again to follow the answer as it's written. Deleting one removes
 * its working trees on the servers too.
 */
@Controller("/api/conversations")
@ExecuteOn(TaskExecutors.BLOCKING)
class ConversationController(
    private val store: ConversationStore,
    private val runner: Runner,
    private val workspaces: Workspaces,
) {
  @Get fun list(): List<ConversationSummary> = store.conversations()

  @Post
  fun start(@Body message: NewMessage): HttpResponse<*> {
    problemWith(message)?.let {
      return HttpResponse.badRequest(ApiError(it))
    }

    val content = message.content.trim()
    val id = store.start(titleOf(content), content)
    runner.wake()
    return HttpResponse.created(Created(id))
  }

  @Get("/{id}")
  fun get(id: UUID): HttpResponse<*> =
      store.conversation(id)?.let { HttpResponse.ok(it) }
          ?: HttpResponse.notFound(ApiError("There's no such conversation"))

  @Post("/{id}/messages")
  fun send(id: UUID, @Body message: NewMessage): HttpResponse<*> {
    problemWith(message)?.let {
      return HttpResponse.badRequest(ApiError(it))
    }

    return queued(store.addMessage(id, message.content.trim()))
  }

  /** Answers the conversation's latest message again, e.g. after its answer failed. */
  @Post("/{id}/retry") fun retry(id: UUID): HttpResponse<*> = queued(store.retry(id))

  @Post("/{id}/cancel")
  fun cancel(id: UUID): HttpResponse<*> {
    store.cancel(id)
    runner.stop(id)
    return HttpResponse.noContent<Any>()
  }

  @Delete("/{id}")
  fun delete(id: UUID): HttpResponse<*> =
      if (store.delete(id)) {
        runner.stop(id)
        workspaces.removeLater(id)
        HttpResponse.noContent<Any>()
      } else {
        HttpResponse.notFound(ApiError("There's no such conversation"))
      }

  private fun queued(result: ConversationStore.QueueResult): HttpResponse<*> =
      when (result) {
        ConversationStore.QueueResult.Queued -> {
          runner.wake()
          HttpResponse.accepted<Any>()
        }
        ConversationStore.QueueResult.NotFound ->
            HttpResponse.notFound(ApiError("There's no such conversation"))
        ConversationStore.QueueResult.Busy ->
            HttpResponse.status<ApiError>(HttpStatus.CONFLICT)
                .body(ApiError("The conversation is being answered"))
      }

  private fun problemWith(message: NewMessage): String? =
      when {
        message.content.isBlank() -> "The message is empty"
        message.content.length > maxMessageLength -> "The message is too long"
        else -> null
      }
}
