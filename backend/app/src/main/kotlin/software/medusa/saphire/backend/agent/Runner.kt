package software.medusa.saphire.backend.agent

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import org.slf4j.LoggerFactory
import software.medusa.saphire.backend.storage.JobStore
import software.medusa.saphire.backend.storage.TakenJob

private val logger = LoggerFactory.getLogger(Runner::class.java)

/**
 * Runs the agent on the queued jobs, a few at a time, in the same process as the API: the API wakes
 * it as it queues a job, and tells it to stop the job of a conversation whose answer was stopped.
 */
class Runner(
    private val jobStore: JobStore,
    private val agent: Agent,
    private val settings: AgentSettings,
) {
  private val running = ConcurrentHashMap<TakenJob, Cancellation>()

  private val slots = Semaphore(settings.concurrency)

  /** Released to make the loop look for jobs now. */
  private val wakeUps = Semaphore(0)

  private val jobThreads = Executors.newVirtualThreadPerTaskExecutor()

  @Volatile private var stopping = false

  /** Carries on with the jobs Saphire was running as it last stopped, and looks for jobs. */
  fun start() {
    val interrupted = jobStore.requeueInterrupted()
    if (interrupted > 0) logger.info("Carrying on with {} interrupted jobs", interrupted)

    Thread.ofPlatform().name("runner-loop").daemon().start(::loop)
    wake()
  }

  /** Looks for jobs now, e.g. as the API queued one. */
  fun wake() {
    wakeUps.release()
  }

  /** Stops the job answering the conversation, if one runs, e.g. as its answer was stopped. */
  fun stop(conversationId: UUID) {
    running.filterKeys { it.conversationId == conversationId }.values.forEach { it.cancel() }
  }

  private fun loop() {
    while (!stopping) {
      try {
        takeJobs()
      } catch (@Suppress("TooGenericExceptionCaught") exception: Exception) {
        logger.warn("Looking for jobs failed", exception)
      }
      wakeUps.acquire()
      // One look serves every wake-up so far
      wakeUps.drainPermits()
    }
  }

  private fun takeJobs() {
    while (!stopping && slots.tryAcquire()) {
      val job =
          try {
            jobStore.take()
          } catch (@Suppress("TooGenericExceptionCaught") exception: Exception) {
            slots.release()
            throw exception
          }

      if (job == null) {
        slots.release()
        return
      }

      val cancellation = Cancellation()
      running[job] = cancellation
      logger.info("Running job {}, attempt {}", job.id, job.attempts)

      jobThreads.execute {
        try {
          agent.run(job, cancellation)
        } catch (@Suppress("TooGenericExceptionCaught") exception: Exception) {
          logger.error("Job {} failed unexpectedly", job.id, exception)
          runCatching { jobStore.finish(job, "failed", "The agent failed unexpectedly") }
        } finally {
          running.remove(job)
          slots.release()
          // A slot is free, and more jobs may be waiting
          wake()
        }
      }
    }
  }

  /**
   * Stops the jobs being run and gives them back, so they're carried on from their last saved step
   * as Saphire starts again.
   */
  fun close() {
    stopping = true
    wake()
    for ((job, cancellation) in running) {
      cancellation.cancel()
      runCatching { jobStore.release(job) }
    }
    jobThreads.shutdown()
  }
}
