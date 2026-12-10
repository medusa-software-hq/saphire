package software.medusa.saphire.backend.remote

import io.micronaut.serde.annotation.Serdeable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.security.PublicKey
import java.time.Duration
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.client.session.ClientSession.ClientSessionEvent
import org.apache.sshd.common.AttributeRepository
import org.apache.sshd.common.SshException
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.util.io.resource.PathResource
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.core.CoreModuleProperties
import org.slf4j.LoggerFactory
import software.medusa.saphire.backend.storage.RemoteServer
import software.medusa.saphire.backend.storage.ServerStore

private val logger = LoggerFactory.getLogger(Connections::class.java)

/** Which server a session is for, kept with it from before it exchanges keys. */
private val serverNameKey = AttributeRepository.AttributeKey<String>()

private const val connectSeconds = 15L

private const val authMinutes = 2L

private const val heartbeatSeconds = 15L

private const val heartbeatMissesAllowed = 4

/** Why [exception] happened, in the words of its first cause, which MINA wraps in its own. */
private fun reasonOf(exception: Throwable): String {
  val root = generateSequence(exception) { it.cause }.last()
  return root.message ?: root.javaClass.simpleName
}

/** How many times a connection the server hung up on is tried. */
private const val connectAttempts = 3

private val retryDelay: Duration = Duration.ofMillis(500)

/** Whether [exception] says the server closed the connection, rather than refused something. */
private fun isHangUp(exception: Throwable): Boolean {
  val reason = generateSequence(exception) { it.cause }.mapNotNull { it.message }.joinToString(" ")
  val refused = Regex("authentication|Server key did not validate|timeout", RegexOption.IGNORE_CASE)
  val closed = Regex("closed|reset|EOF|broken pipe", RegexOption.IGNORE_CASE)
  if (exception is HangUpException || exception is java.io.EOFException) return true
  return closed.containsMatchIn(reason) && !refused.containsMatchIn(reason)
}

/** How Saphire connects to the remote servers. */
data class SshSettings(
    /** The ssh-agent's socket, asked again at each connection; `SSH_AUTH_SOCK` by default. */
    val agentSocket: () -> String? = { System.getenv("SSH_AUTH_SOCK") },
    /** For connecting and exchanging keys, and for signing in with a key file. */
    val connectTimeout: Duration = Duration.ofSeconds(connectSeconds),
    /** For signing in with the agent: long enough to touch a hardware key as it signs. */
    val authTimeout: Duration = Duration.ofMinutes(authMinutes),
    /** How often a quiet connection is checked, so one that died is noticed. */
    val heartbeatInterval: Duration = Duration.ofSeconds(heartbeatSeconds),
    /** How many checks may go unanswered before the connection is taken as dead. */
    val heartbeatMisses: Int = heartbeatMissesAllowed,
)

/** The server hung up, or stopped answering, before Saphire signed in: worth trying again. */
private class HangUpException(message: String) : IOException(message)

/** A server couldn't be reached, or refused what was asked of it. */
class RemoteException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** How Saphire's connection to a server is. */
@Serdeable
data class ConnectionState(
    val status: Status,
    /** Why it last failed, or why it was closed. */
    val error: String? = null,
) {
  @Serdeable
  enum class Status {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    FAILED,
  }
}

/**
 * Saphire's connections to the remote servers: one SSH session for each, in this process, opened
 * when it's first needed, or when the user asks, and opened again when it's needed after it closed.
 * Every command, and every stream of a sync, is a channel of it. It forwards nothing and opens no
 * socket on this machine, so nothing else here can use it; it closes as Saphire stops.
 *
 * Saphire signs in with the ssh-agent, or the key file the server's settings name, and reads
 * nothing of `~/.ssh`. A server's host key is kept the first time Saphire connects to it, and any
 * other key refused afterwards.
 */
class Connections(
    private val store: ServerStore,
    private val settings: SshSettings = SshSettings(),
) : AutoCloseable {
  private class Entry {
    val lock = ReentrantLock()
    @Volatile var session: ClientSession? = null
    @Volatile var state = ConnectionState(ConnectionState.Status.DISCONNECTED)
    /** Why the last host key was refused. */
    @Volatile var hostKeyProblem: String? = null
  }

  private val entries = ConcurrentHashMap<String, Entry>()

  private val client =
      SshClient.setUpDefaultClient().apply {
        // Saphire's own settings, not `~/.ssh`'s
        hostConfigEntryResolver = HostConfigEntryResolver.EMPTY
        keyIdentityProvider = KeyIdentityProvider.EMPTY_KEYS_PROVIDER
        userAuthFactories = listOf(UserAuthPublicKeyFactory.INSTANCE)
        serverKeyVerifier = { session, _, key -> verify(session, key) }
        agentFactory =
            UnixSocketAgentFactory(settings.agentSocket) { session ->
              val name = (session as? ClientSession)?.let(::serverOf)
              name != null && store.server(name)?.identityFile == null
            }
        CoreModuleProperties.HEARTBEAT_INTERVAL.set(this, settings.heartbeatInterval)
        CoreModuleProperties.HEARTBEAT_NO_REPLY_MAX.set(this, settings.heartbeatMisses)
        CoreModuleProperties.AUTH_TIMEOUT.set(this, settings.authTimeout)
        start()
      }

  /** The key pairs in the private key file [file], or why there are none Saphire can use. */
  private fun keysIn(file: String): List<KeyPair> {
    val path = Path.of(file.replaceFirst(Regex("^~(?=/|$)"), System.getProperty("user.home")))
    if (!Files.isReadable(path)) throw RemoteException("Can't read the key file `$file`")
    val keys =
        try {
          Files.newInputStream(path).use {
            SecurityUtils.loadKeyPairIdentities(null, PathResource(path), it, null)
          }
        } catch (exception: GeneralSecurityException) {
          throw RemoteException(
              "Can't read the key file `$file`: ${reasonOf(exception)}",
              exception,
          )
        } catch (exception: IOException) {
          throw RemoteException(
              "Can't read the key file `$file`: ${reasonOf(exception)}. If it has a passphrase, " +
                  "add it to the ssh-agent and leave the key file empty",
              exception,
          )
        }
    if (keys == null || !keys.iterator().hasNext()) {
      throw RemoteException(
          "There's no private key in `$file`: name the private key file, like `~/.ssh/id_ed25519`, " +
              "not its `.pub`"
      )
    }
    return keys.toList()
  }

  /** The name of the server [session] is for, as it was given as it connected. */
  private fun serverOf(session: ClientSession): String? =
      session.connectionContext?.getAttribute(serverNameKey)

  private fun entry(name: String) = entries.computeIfAbsent(name) { Entry() }

  fun state(name: String): ConnectionState =
      entries[name]?.state ?: ConnectionState(ConnectionState.Status.DISCONNECTED)

  /** The open session to [name], connecting to it if there's none. */
  fun session(name: String): ClientSession {
    val entry = entry(name)
    entry.lock.withLock {
      entry.session
          ?.takeIf { it.isOpen && it.isAuthenticated }
          ?.let {
            return it
          }
      val server = store.server(name) ?: throw RemoteException("There's no server named `$name`")
      entry.state = ConnectionState(ConnectionState.Status.CONNECTING)
      try {
        return connectRetrying(server, entry).also {
          entry.session = it
          entry.state = ConnectionState(ConnectionState.Status.CONNECTED)
        }
      } catch (exception: IOException) {
        val message =
            entry.hostKeyProblem
                ?: "Connecting to ${server.user}@${server.host}:${server.port} failed: " +
                    reasonOf(exception)
        entry.hostKeyProblem = null
        entry.state = ConnectionState(ConnectionState.Status.FAILED, message)
        logger.warn("Connecting to {} failed", name, exception)
        throw RemoteException(message, exception)
      } finally {
        if (entry.state.status == ConnectionState.Status.CONNECTING) {
          entry.state =
              ConnectionState(ConnectionState.Status.FAILED, "Connecting failed unexpectedly")
        }
      }
    }
  }

  /**
   * Connects, trying again a few times when the server hung up before Saphire signed in, as some
   * servers' SSH daemons do now and then. A refused host key, or sign-in, isn't tried again, so a
   * hardware key isn't asked to sign again for nothing.
   */
  private fun connectRetrying(server: RemoteServer, entry: Entry): ClientSession {
    var attempt = 1
    while (true) {
      try {
        return connect(server, entry)
      } catch (exception: IOException) {
        if (attempt >= connectAttempts || entry.hostKeyProblem != null || !isHangUp(exception)) {
          throw exception
        }
        logger.info("{} hung up as Saphire connected; trying again", server.name)
        Thread.sleep(retryDelay.toMillis() * attempt)
        attempt++
      }
    }
  }

  private fun connect(server: RemoteServer, entry: Entry): ClientSession {
    // Read before connecting, so a key file that won't do fails at once, and isn't tried again
    val keys = server.identityFile?.let(::keysIn).orEmpty()
    val context = AttributeRepository.ofKeyValuePair(serverNameKey, server.name)
    val session =
        client
            .connect(server.user, server.host, server.port, context, null)
            .verify(settings.connectTimeout)
            .session
    try {
      keys.forEach(session::addPublicKeyIdentity)
      // The keys are exchanged first, which takes no touch of a hardware key: a server that hangs
      // there is noticed soon, and tried again
      val ready =
          session.waitFor(
              EnumSet.of(ClientSessionEvent.WAIT_AUTH, ClientSessionEvent.CLOSED),
              settings.connectTimeout,
          )
      if (ClientSessionEvent.TIMEOUT in ready) {
        throw HangUpException(
            "The server didn't exchange keys in ${settings.connectTimeout.seconds} s"
        )
      }
      // Only the agent may wait for a touch of a hardware key
      val withAgent = server.identityFile == null
      try {
        session.auth().verify(if (withAgent) settings.authTimeout else settings.connectTimeout)
      } catch (exception: SshException) {
        // A key file signs at once: a sign-in that takes this long is a server that stopped
        if (!withAgent && exception.message.orEmpty().contains("timeout", ignoreCase = true)) {
          throw HangUpException("The server stopped answering as Saphire signed in")
        }
        throw exception
      }
    } catch (exception: IOException) {
      session.close(true)
      throw exception
    }

    session.addSessionListener(
        object : SessionListener {
          override fun sessionClosed(closed: Session) {
            if (entry.session === closed) {
              entry.session = null
              entry.state =
                  ConnectionState(
                      ConnectionState.Status.DISCONNECTED,
                      if (entry.state.status == ConnectionState.Status.CONNECTED) {
                        "The connection was lost"
                      } else null,
                  )
            }
          }
        }
    )
    logger.info("Connected to {}", server.name)
    return session
  }

  private fun verify(session: ClientSession, key: PublicKey): Boolean {
    val name = serverOf(session) ?: return false
    val offered = PublicKeyEntry.toString(key)
    if (store.trustHostKey(name, offered)) return true
    entry(name).hostKeyProblem =
        "The host key of `$name` isn't the one Saphire kept the first time it connected " +
            "(now ${KeyUtils.getFingerPrint(key)}). If the server was reinstalled, forget its " +
            "host key in Saphire and connect again."
    return false
  }

  /** Closes the session to [name], if there's one; it's opened again when it's needed. */
  fun disconnect(name: String) {
    val entry = entries[name] ?: return
    entry.lock.withLock {
      val session = entry.session
      entry.session = null
      entry.state = ConnectionState(ConnectionState.Status.DISCONNECTED)
      session?.close(false)
    }
  }

  override fun close() {
    entries.keys.forEach(::disconnect)
    client.stop()
  }
}
