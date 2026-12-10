package software.medusa.saphire.backend.remote

import java.io.EOFException
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Path
import java.security.PublicKey
import org.apache.sshd.agent.SshAgent
import org.apache.sshd.agent.SshAgentFactory
import org.apache.sshd.agent.SshAgentServer
import org.apache.sshd.agent.common.AbstractAgentProxy
import org.apache.sshd.common.FactoryManager
import org.apache.sshd.common.channel.ChannelFactory
import org.apache.sshd.common.session.ConnectionService
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionContext
import org.apache.sshd.common.util.buffer.Buffer
import org.apache.sshd.common.util.buffer.ByteArrayBuffer

/** The longest answer an agent may give; far more than a list of keys or a signature takes. */
private const val maxAnswerLength = 256 * 1024

/**
 * The ssh-agent at the Unix socket [socket], like the one `SSH_AUTH_SOCK` names, asked for keys and
 * signatures over JDK's own Unix sockets. [awaitingSignature] hears when Saphire starts waiting for
 * a signature, which may take a while (a hardware key, like a YubiKey, may wait for a touch), and
 * when the wait is over.
 */
class UnixSocketAgent(socket: Path, private val awaitingSignature: (Boolean) -> Unit = {}) :
    AbstractAgentProxy(null) {
  private val channel =
      SocketChannel.open(StandardProtocolFamily.UNIX).apply {
        connect(UnixDomainSocketAddress.of(socket))
      }

  override fun isOpen() = channel.isOpen

  override fun close() {
    super.close()
    channel.close()
  }

  override fun sign(
      session: SessionContext?,
      key: PublicKey,
      algo: String?,
      data: ByteArray?,
  ): Map.Entry<String, ByteArray> {
    awaitingSignature(true)
    try {
      return super.sign(session, key, algo, data)
    } finally {
      awaitingSignature(false)
    }
  }

  @Synchronized
  override fun request(buffer: Buffer): Buffer {
    // The request was made with room for its length before it
    val end = buffer.wpos()
    buffer.wpos(0)
    buffer.putUInt((end - Integer.BYTES).toLong())
    buffer.wpos(end)
    writeFully(ByteBuffer.wrap(buffer.array(), buffer.rpos(), buffer.available()))

    val header = readFully(Integer.BYTES)
    val length = header.int
    if (length !in 1..maxAnswerLength) throw IOException("The ssh-agent answered $length bytes")
    return ByteArrayBuffer(readFully(length).array())
  }

  private fun writeFully(bytes: ByteBuffer) {
    while (bytes.hasRemaining()) channel.write(bytes)
  }

  private fun readFully(length: Int): ByteBuffer {
    val bytes = ByteBuffer.allocate(length)
    while (bytes.hasRemaining()) {
      if (channel.read(bytes) < 0) throw EOFException("The ssh-agent closed the connection")
    }
    return bytes.flip()
  }
}

/** No keys: for a session that signs in with a key file, not the agent. */
private object NoAgent : SshAgent {
  override fun isOpen() = true

  override fun close() = Unit

  override fun getIdentities() = emptyList<Map.Entry<java.security.PublicKey, String>>()

  override fun sign(
      session: org.apache.sshd.common.session.SessionContext?,
      key: java.security.PublicKey?,
      algo: String?,
      data: ByteArray?,
  ): Map.Entry<String, ByteArray> = throw IOException("No ssh-agent is used for this server")

  override fun addIdentity(
      key: java.security.KeyPair?,
      comment: String?,
      vararg constraints: org.apache.sshd.agent.SshAgentKeyConstraint?,
  ) = throw UnsupportedOperationException()

  override fun removeIdentity(key: java.security.PublicKey?) = throw UnsupportedOperationException()

  override fun removeAllIdentities() = throw UnsupportedOperationException()
}

/**
 * Gives a session the ssh-agent at the socket [socket] names, when [usesAgent] says the session
 * signs in with it, telling [awaitingSignature] when the session waits for the agent's signature;
 * and forwards no agent to the servers.
 */
class UnixSocketAgentFactory(
    private val socket: () -> String?,
    private val usesAgent: (Session) -> Boolean,
    private val awaitingSignature: (Session, Boolean) -> Unit = { _, _ -> },
) : SshAgentFactory {
  override fun getChannelForwardingFactories(manager: FactoryManager?) = emptyList<ChannelFactory>()

  override fun createClient(session: Session, manager: FactoryManager?): SshAgent {
    if (!usesAgent(session)) return NoAgent
    val path = socket() ?: throw IOException("No ssh-agent: SSH_AUTH_SOCK isn't set")
    return UnixSocketAgent(Path.of(path)) { awaitingSignature(session, it) }
  }

  override fun createServer(service: ConnectionService?): SshAgentServer =
      throw UnsupportedOperationException("Saphire forwards no ssh-agent")
}
