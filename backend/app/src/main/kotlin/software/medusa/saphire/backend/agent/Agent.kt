package software.medusa.saphire.backend.agent

import java.io.IOException
import org.slf4j.LoggerFactory
import software.medusa.saphire.backend.storage.ChatMessage
import software.medusa.saphire.backend.storage.JobStore
import software.medusa.saphire.backend.storage.TakenJob
import software.medusa.saphire.backend.storage.ToolCall

private val logger = LoggerFactory.getLogger(Agent::class.java)

/** How often the answer being written is saved, for the person to watch. */
private const val partialIntervalMillis = 300L

/**
 * Answers a conversation's latest message: asks the model, runs the tools it calls, and asks again
 * until it answers without calling any. Saves each step as it's done, so a job cut short as Saphire
 * stopped carries on from the last saved step.
 */
class Agent(
    private val jobStore: JobStore,
    private val llmClient: LlmClient,
    private val tools: Tools,
    private val settings: AgentSettings,
) {
  fun run(job: TakenJob, cancellation: Cancellation) {
    if (job.attempts > settings.maxAttempts) {
      jobStore.finish(
          job,
          "failed",
          "The answer was started ${job.attempts - 1} times and never ended",
      )
      return
    }

    try {
      answer(job, cancellation)
    } catch (_: CancelledException) {
      logger.info("Job {} was stopped", job.id)
    } catch (_: LlmNotConfiguredException) {
      jobStore.finish(job, "failed", "No API key is configured: set SAPHIRE_LLM_API_KEY")
    } catch (exception: LlmFailedException) {
      logger.warn("Asking the model failed in job {}", job.id, exception)
      jobStore.finish(job, "failed", "Asking the model failed")
    } catch (exception: IOException) {
      logger.warn("Reaching the model failed in job {}", job.id, exception)
      jobStore.finish(job, "failed", "Reaching the model failed")
    }
  }

  private fun answer(job: TakenJob, cancellation: Cancellation) {
    var steps = 0

    while (true) {
      cancellation.throwIfCancelled()
      val messages = jobStore.messages(job)

      // Calls the model made that weren't answered yet, e.g. before Saphire last stopped
      val pending = pendingCalls(messages)
      if (pending.isNotEmpty()) {
        for (call in pending) {
          cancellation.throwIfCancelled()
          val result = tools.call(job.conversationId, call, cancellation)
          save(job, ChatMessage("tool", result, toolCallId = call.id))
        }
        continue
      }

      val last = messages.lastOrNull()
      if (last?.role == "assistant") {
        // Answered already, before Saphire could end the job
        jobStore.finish(job, "done")
        return
      }

      if (steps == settings.maxSteps) {
        jobStore.finish(job, "failed", "The agent took more than ${settings.maxSteps} steps")
        return
      }
      steps++

      val completion = complete(job, messages, cancellation)
      if (completion.content.isBlank() && completion.toolCalls.isEmpty()) {
        throw LlmFailedException("The model answered nothing")
      }
      save(job, completion.message)
    }
  }

  private fun complete(
      job: TakenJob,
      messages: List<ChatMessage>,
      cancellation: Cancellation,
  ): Completion {
    val written = StringBuilder()
    var savedAt = 0L

    return llmClient.complete(messages, tools.definitions(job.conversationId), cancellation) { piece
      ->
      written.append(piece)
      val now = System.currentTimeMillis()
      if (now - savedAt >= partialIntervalMillis) {
        savedAt = now
        if (!jobStore.setPartial(job, written.toString())) cancellation.cancel()
      }
    }
  }

  private fun save(job: TakenJob, message: ChatMessage) {
    if (!jobStore.append(job, message)) throw CancelledException()
  }

  private fun pendingCalls(messages: List<ChatMessage>): List<ToolCall> {
    val lastCalling = messages.indexOfLast { it.role == "assistant" && it.toolCalls != null }
    if (lastCalling == -1) return emptyList()

    val answered =
        messages.drop(lastCalling + 1).filter { it.role == "tool" }.mapNotNull { it.toolCallId }

    return messages[lastCalling].toolCalls.orEmpty().filter { it.id !in answered }
  }
}
