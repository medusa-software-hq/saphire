package software.medusa.saphire.backend.remote

import java.io.IOException
import java.security.PublicKey
import java.time.Duration
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
import org.apache.sshd.core.CoreModuleProperties
import org.slf4j.LoggerFactory
import software.medusa.saphire.backend.remote.ConnectionState.Status
import software.medusa.saphire.backend.storage.RemoteServer
import software.medusa.saphire.backend.storage.ServerStore

private val logger = LoggerFactory.getLogger(Connections::class.java)

/** Which server a session is for, kept with it from before it exchanges keys. */
private val serverNameKey = AttributeRepository.AttributeKey<String>()

/** The name of the server [session] is for, as it was given as it connected. */
private fun serverOf(session: ClientSession): String? =
    session.connectionContext?.getAttribute(serverNameKey)

private const val connectSeconds = 15L

private const val authMinutes = 2L

private const val heartbeatSeconds = 15L

private const val heartbeatMissesAllowed = 4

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
open class RemoteException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The user closed a connection as it was being opened. */
private class CancelledException(name: String) :
    RemoteException("Connecting to `$name` was cancelled")

/**
 * Saphire's connections to the remote servers: one SSH session for each, in this process, opened
 * when it's first needed, or when the user asks, and opened again when it's needed after it closed.
 * Every command, and every stream of a sync, is a channel of it. It forwards nothing and opens no
 * socket on this machine, so nothing else here can use it; it closes as Saphire stops.
 *
 * Each connection's [ConnectionState] follows every step of opening it, and those who listen with
 * [onChange] hear of each step. A connection being opened can be cancelled with [disconnect].
 *
 * Saphire signs in with the ssh-agent, or the key file the server's settings name, and reads
 * nothing of `~/.ssh`. A server's host key is kept the first time Saphire connects to it, and any
 * other key refused afterwards.
 */
class Connections(
    private val store: ServerStore,
    private val settings: SshSettings = SshSettings(),
) : AutoCloseable {
  private inner class Entry(val name: String) {
    /** Held while the connection is opened, so it's opened once for all who need it. */
    val lock = ReentrantLock()
    @Volatile var session: ClientSession? = null
    @Volatile var state = ConnectionState(Status.DISCONNECTED)
    /** Why the last host key was refused. */
    @Volatile var hostKeyProblem: String? = null
    /** Moved on by [disconnect], so a connection being opened knows it was cancelled. */
    val generation = AtomicInteger()
    /** Stops the connection being opened, at whichever step it is. */
    @Volatile var abort: (() -> Unit)? = null

    fun moveTo(state: ConnectionState) {
      this.state = state
      listeners.forEach { it(name) }
    }

    /** Moves between [Status.SIGNING_IN] and [Status.AWAITING_SIGNATURE], keeping the deadline. */
    fun awaitingSignature(awaiting: Boolean) {
      val (from, to) =
          if (awaiting) Status.SIGNING_IN to Status.AWAITING_SIGNATURE
          else Status.AWAITING_SIGNATURE to Status.SIGNING_IN
      val state = state
      if (state.status == from) moveTo(state.copy(status = to))
    }

    /** Throws if the connection opened as of [generation] was cancelled since. */
    fun checkCurrent(generation: Int) {
      if (this.generation.get() != generation) throw CancelledException(name)
    }

    /** Lets [disconnect] stop the step being taken with [abort]; stops it at once if it's late. */
    fun abortWith(generation: Int, abort: () -> Unit) {
      this.abort = abort
      if (this.generation.get() != generation) {
        abort()
        throw CancelledException(name)
      }
    }
  }

  private val entries = ConcurrentHashMap<String, Entry>()

  private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

  private val client =
      SshClient.setUpDefaultClient().apply {
        // Saphire's own settings, not `~/.ssh`'s
        hostConfigEntryResolver = HostConfigEntryResolver.EMPTY
        keyIdentityProvider = KeyIdentityProvider.EMPTY_KEYS_PROVIDER
        userAuthFactories = listOf(UserAuthPublicKeyFactory.INSTANCE)
        serverKeyVerifier = { session, _, key -> verify(session, key) }
        agentFactory =
            UnixSocketAgentFactory(
                settings.agentSocket,
                usesAgent = { session ->
                  val name = (session as? ClientSession)?.let(::serverOf)
                  name != null && store.server(name)?.identityFile == null
                },
                awaitingSignature = { session, awaiting ->
                  val name = (session as? ClientSession)?.let(::serverOf)
                  name?.let(entries::get)?.awaitingSignature(awaiting)
                },
            )
        CoreModuleProperties.HEARTBEAT_INTERVAL.set(this, settings.heartbeatInterval)
        CoreModuleProperties.HEARTBEAT_NO_REPLY_MAX.set(this, settings.heartbeatMisses)
        CoreModuleProperties.AUTH_TIMEOUT.set(this, settings.authTimeout)
        start()
      }

  private fun entry(name: String) = entries.computeIfAbsent(name) { Entry(it) }

  /** Calls [listener] with a server's name each time its connection's state changes. */
  fun onChange(listener: (String) -> Unit) {
    listeners += listener
  }

  fun state(name: String): ConnectionState =
      entries[name]?.state ?: ConnectionState(Status.DISCONNECTED)

  /**
   * Opens the connection to [name] in the background, unless it's open or being opened; its state
   * tells how it goes.
   */
  fun connectInBackground(name: String) {
    val status = state(name).status
    if (status == Status.CONNECTED || status.opening) return
    Thread.ofVirtual().name("connect-$name").start {
      try {
        session(name)
      } catch (_: RemoteException) {
        // Its state says why
      }
    }
  }

  /**
   * The open session to [name], if there's one; none otherwise, or while it's being opened. Never
   * connects, nor waits for a connection being opened.
   */
  fun openSession(name: String): ClientSession? =
      entries[name]?.session?.takeIf { it.isOpen && it.isAuthenticated }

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
      val generation = entry.generation.get()
      try {
        return connectRetrying(server, entry, generation).also {
          entry.session = it
          entry.moveTo(ConnectionState(Status.CONNECTED))
        }
      } catch (exception: CancelledException) {
        logger.info("Connecting to {} was cancelled", name)
        entry.moveTo(ConnectionState(Status.DISCONNECTED))
        throw exception
      } catch (exception: IOException) {
        val hostKeyProblem = entry.hostKeyProblem
        entry.hostKeyProblem = null
        val message =
            hostKeyProblem
                ?: "Connecting to ${server.user}@${server.host}:${server.port} failed: " +
                    reasonOf(exception)
        val status = if (hostKeyProblem != null) Status.HOST_KEY_CHANGED else Status.FAILED
        entry.moveTo(ConnectionState(status, message))
        logger.warn("Connecting to {} failed", name, exception)
        throw RemoteException(message, exception)
      } finally {
        entry.abort = null
        if (entry.state.status.opening) {
          entry.moveTo(ConnectionState(Status.FAILED, "Connecting failed unexpectedly"))
        }
      }
    }
  }

  /**
   * Connects, trying again a few times when the server hung up before Saphire signed in, as some
   * servers' SSH daemons do now and then. A refused host key, or sign-in, isn't tried again, so a
   * hardware key isn't asked to sign again for nothing.
   */
  private fun connectRetrying(server: RemoteServer, entry: Entry, generation: Int): ClientSession {
    var attempt = 1
    while (true) {
      try {
        return connect(server, entry, generation, attempt)
      } catch (exception: IOException) {
        // Closing it as it opened is what stopped it
        entry.checkCurrent(generation)
        if (attempt >= connectAttempts || entry.hostKeyProblem != null || !isHangUp(exception)) {
          throw exception
        }
        logger.info("{} hung up as Saphire connected; trying again", server.name)
        Thread.sleep(retryDelay.toMillis() * attempt)
        attempt++
      }
    }
  }

  private fun connect(
      server: RemoteServer,
      entry: Entry,
      generation: Int,
      attempt: Int,
  ): ClientSession {
    fun step(status: Status, timeout: Duration) =
        entry.moveTo(
            ConnectionState(
                status,
                attempt = attempt,
                attempts = connectAttempts,
                deadline = System.currentTimeMillis() + timeout.toMillis(),
            )
        )

    entry.checkCurrent(generation)
    // Read before connecting, so a key file that won't do fails at once, and isn't tried again
    val keys = server.identityFile?.let(::keysIn).orEmpty()
    step(Status.CONNECTING, settings.connectTimeout)
    val context = AttributeRepository.ofKeyValuePair(serverNameKey, server.name)
    val future = client.connect(server.user, server.host, server.port, context, null)
    entry.abortWith(generation) { future.cancel() }
    val session = future.verify(settings.connectTimeout).session
    try {
      entry.abortWith(generation) { session.close(true) }
      keys.forEach(session::addPublicKeyIdentity)
      // The keys are exchanged first, which takes no touch of a hardware key: a server that hangs
      // there is noticed soon, and tried again
      step(Status.EXCHANGING_KEYS, settings.connectTimeout)
      val ready =
          session.waitFor(
              EnumSet.of(ClientSessionEvent.WAIT_AUTH, ClientSessionEvent.CLOSED),
              settings.connectTimeout,
          )
      entry.checkCurrent(generation)
      if (ClientSessionEvent.TIMEOUT in ready) {
        throw HangUpException(
            "The server didn't exchange keys in ${settings.connectTimeout.seconds} s"
        )
      }
      // Only the agent may wait for a touch of a hardware key
      val withAgent = server.identityFile == null
      val authTimeout = if (withAgent) settings.authTimeout else settings.connectTimeout
      step(Status.SIGNING_IN, authTimeout)
      try {
        session.auth().verify(authTimeout)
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
          @Volatile private var problem: String? = null

          override fun sessionException(session: Session, throwable: Throwable) {
            problem = reasonOf(throwable)
          }

          override fun sessionClosed(closed: Session) {
            if (entry.session === closed) {
              entry.session = null
              val why = problem?.let { ": $it" }.orEmpty()
              entry.moveTo(ConnectionState(Status.LOST, "The connection was lost$why"))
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

  /**
   * Closes the session to [name], if there's one, or stops it being opened; it's opened again when
   * it's needed.
   */
  fun disconnect(name: String) {
    val entry = entries[name] ?: return
    entry.generation.incrementAndGet()
    entry.abort?.invoke()
    entry.lock.withLock {
      val session = entry.session
      entry.session = null
      entry.moveTo(ConnectionState(Status.DISCONNECTED))
      session?.close(false)
    }
  }

  override fun close() {
    listeners.clear()
    entries.keys.forEach(::disconnect)
    client.stop()
  }
}
