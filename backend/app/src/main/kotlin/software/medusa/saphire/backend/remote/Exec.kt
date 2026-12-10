package software.medusa.saphire.backend.remote

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.Duration
import java.util.EnumSet
import org.apache.sshd.client.channel.ClientChannelEvent
import org.apache.sshd.client.session.ClientSession
import software.medusa.saphire.backend.agent.Cancellation

/** What a command run on a server did. */
data class ExecResult(
    /** What it wrote, to its output and its errors as one, cut in the middle if it's too long. */
    val output: String,
    /** Its exit status; none if it was stopped as it took too long, or killed by a signal. */
    val exitStatus: Int?,
    val timedOut: Boolean,
)

/**
 * Keeps the first and the last [half] bytes written to it, and counts those it drops between them.
 */
class HeadAndTail(private val half: Int) : OutputStream() {
  private val head = ByteArrayOutputStream()
  private val tail = ByteArray(half)
  private var tailLength = 0L

  @Synchronized
  override fun write(byte: Int) {
    if (head.size() < half) {
      head.write(byte)
    } else {
      tail[(tailLength % half).toInt()] = byte.toByte()
      tailLength++
    }
  }

  @Synchronized
  override fun write(bytes: ByteArray, offset: Int, length: Int) {
    for (index in offset until offset + length) write(bytes[index].toInt())
  }

  @Synchronized
  override fun toString(): String {
    val kept = minOf(tailLength, half.toLong()).toInt()
    val start = ((tailLength - kept) % half).toInt()
    val last = ByteArray(kept) { tail[(start + it) % half] }
    val dropped = tailLength - kept
    val middle = if (dropped > 0) "\n[… $dropped bytes left out …]\n" else ""
    return head.toString(Charsets.UTF_8) + middle + String(last, Charsets.UTF_8)
  }
}

/** Keeps this much of what a command writes from its start, and as much from its end. */
private const val keptOutputHalf = 16 * 1024

/**
 * Runs [command] on the server [name], with its user's shell, in its home directory, with no input
 * and no terminal, connecting to it if Saphire isn't. Gives up on it after [timeout], closing its
 * channel, which hangs it up; and as soon as [cancellation] is cancelled.
 */
fun Connections.exec(
    name: String,
    command: String,
    timeout: Duration,
    cancellation: Cancellation,
): ExecResult = session(name).exec(command, timeout, cancellation)

/**
 * Runs [command] on the server [name] as [exec] does, but only if Saphire is connected to it: it
 * never connects, so no key is asked to sign for it. None if Saphire isn't connected.
 */
fun Connections.execIfConnected(
    name: String,
    command: String,
    timeout: Duration,
    cancellation: Cancellation,
): ExecResult? = openSession(name)?.exec(command, timeout, cancellation)

private fun ClientSession.exec(
    command: String,
    timeout: Duration,
    cancellation: Cancellation,
): ExecResult {
  val output = HeadAndTail(keptOutputHalf)
  val channel = createExecChannel(command)
  channel.out = output
  channel.err = output

  return cancellation.closingOnCancel(channel) {
    channel.open().verify(timeout)
    // No input: a command that reads it ends rather than waits
    channel.invertedIn.close()
    val events = channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), timeout)
    cancellation.throwIfCancelled()
    val timedOut = ClientChannelEvent.TIMEOUT in events
    ExecResult(output.toString(), if (timedOut) null else channel.exitStatus, timedOut)
  }
}
