package software.medusa.saphire.backend.remote

import io.micronaut.serde.annotation.Serdeable

/**
 * How Saphire's connection to a server is, step by step, as the user would want to follow it: a
 * connection goes through [Status.CONNECTING], [Status.EXCHANGING_KEYS] and [Status.SIGNING_IN]
 * (with [Status.AWAITING_SIGNATURE] while the ssh-agent signs) to [Status.CONNECTED], or stops at
 * one of them, in [Status.FAILED] or [Status.HOST_KEY_CHANGED]. A connection that dies once open is
 * [Status.LOST]; one the user closes, or cancels, is [Status.DISCONNECTED].
 */
@Serdeable
data class ConnectionState(
    val status: Status,
    /** Why it failed, or was lost. */
    val error: String? = null,
    /** Which try this is, from 1, while connecting: a server that hangs up is tried again. */
    val attempt: Int? = null,
    /** How many tries there are at most, while connecting. */
    val attempts: Int? = null,
    /** When this step gives up, in milliseconds since the epoch, while connecting. */
    val deadline: Long? = null,
    /** When the connection came to this state, in milliseconds since the epoch. */
    val since: Long = System.currentTimeMillis(),
) {
  @Serdeable
  enum class Status {
    /** Not open, and nothing went wrong: never opened, or closed by the user. */
    DISCONNECTED,
    /** Opening the TCP connection. */
    CONNECTING,
    /** Agreeing on the encryption, and checking the server's host key. */
    EXCHANGING_KEYS,
    /** Signing in, with the key file or the ssh-agent. */
    SIGNING_IN,
    /**
     * Signing in, waiting for the ssh-agent's signature, which may take a while: a hardware key may
     * wait for a touch, or the agent for a confirmation.
     */
    AWAITING_SIGNATURE,
    CONNECTED,
    /** It was open, and died: it's opened again when it's next needed. */
    LOST,
    /** Connecting failed, for [error]. */
    FAILED,
    /** The server showed another host key than the one Saphire kept: it may not be the server. */
    HOST_KEY_CHANGED;

    /** Whether a connection is being opened. */
    val opening: Boolean
      get() =
          this == CONNECTING ||
              this == EXCHANGING_KEYS ||
              this == SIGNING_IN ||
              this == AWAITING_SIGNATURE
  }
}
