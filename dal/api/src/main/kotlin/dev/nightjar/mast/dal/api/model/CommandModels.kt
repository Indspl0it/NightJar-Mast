package dev.nightjar.mast.dal.api.model

import dev.nightjar.mast.dal.api.plugin.RefuseReason

/**
 * The connection state of the modem command channel.
 *
 * @since apiLevel 1
 */
public enum class ChannelState {
    /** No connection to the modem exists. */
    DISCONNECTED,

    /** The channel is connecting. */
    CONNECTING,

    /** The channel accepts commands. */
    READY,

    /** The channel accepts commands, but some commands do not work. */
    DEGRADED,
}

/**
 * The result of one modem command.
 *
 * @since apiLevel 1
 */
public sealed interface CommandOutcome {
    /**
     * The command completed.
     *
     * @property payload The reply bytes. The format depends on the command.
     */
    public data class Success(public val payload: ByteArray) : CommandOutcome {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Success && payload.contentEquals(other.payload))

        override fun hashCode(): Int = payload.contentHashCode()

        override fun toString(): String = "Success(payload=${payload.size} bytes)"
    }

    /**
     * A safety check stopped the command, for example a file path that is not on the allow-list.
     *
     * @property reason The check that stopped the command.
     * @property detail A short technical description for logs. It never contains an identifier.
     */
    public data class Refused(public val reason: RefuseReason, public val detail: String) : CommandOutcome

    /** The modem did not reply before the timeout. */
    public data object Timeout : CommandOutcome

    /**
     * The command did not complete.
     *
     * @property error A short technical description for logs. It never contains an identifier.
     */
    public data class Failed(public val error: String) : CommandOutcome

    /** This device or backend does not support the command. */
    public data object Unsupported : CommandOutcome
}
