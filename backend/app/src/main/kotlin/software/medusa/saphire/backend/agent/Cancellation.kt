package software.medusa.saphire.backend.agent

/** The work was stopped: the job was cancelled, or Saphire is stopping. */
class CancelledException : RuntimeException("The work was stopped")

/**
 * Lets one thread stop another's work: work checks [throwIfCancelled] between its steps, and a
 * stream it reads is closed on [cancel], which ends a read blocked on it.
 */
class Cancellation {
  @Volatile
  var isCancelled = false
    private set

  private var current: AutoCloseable? = null

  fun cancel() {
    val closeable =
        synchronized(this) {
          isCancelled = true
          current.also { current = null }
        }
    runCatching { closeable?.close() }
  }

  fun throwIfCancelled() {
    if (isCancelled) throw CancelledException()
  }

  /** A read that failed because the stream was closed under it was cancelled. */
  private fun cancelledOr(exception: Exception): Exception =
      if (isCancelled) CancelledException() else exception

  /** Runs [block] with [closeable], closing it after, or as soon as the work is cancelled. */
  fun <C : AutoCloseable, T> closingOnCancel(closeable: C, block: (C) -> T): T {
    synchronized(this) {
      if (isCancelled) {
        closeable.close()
        throw CancelledException()
      }
      current = closeable
    }

    try {
      return block(closeable)
    } catch (exception: java.io.IOException) {
      throw cancelledOr(exception)
    } catch (@Suppress("TooGenericExceptionCaught") exception: RuntimeException) {
      // E.g. an UncheckedIOException, from reading lines
      throw cancelledOr(exception)
    } finally {
      synchronized(this) { current = null }
      runCatching { closeable.close() }
    }
  }
}
