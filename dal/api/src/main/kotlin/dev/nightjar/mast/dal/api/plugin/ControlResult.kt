package dev.nightjar.mast.dal.api.plugin

/**
 * The result of every method that changes modem, network or location state.
 *
 * @since apiLevel 1
 */
public sealed interface ControlResult {
    /**
     * The change is applied.
     *
     * @property readBack The value read back after the change, or null when the control has no
     *   read-back. Equality compares the bytes.
     * @property oldValueNotSaved True when the change was applied but the old value could not be
     *   read or saved, so a restore has nothing to put back.
     */
    public data class Done(
        public val readBack: ByteArray?,
        public val oldValueNotSaved: Boolean = false,
    ) : ControlResult {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Done) return false
            if (oldValueNotSaved != other.oldValueNotSaved) return false
            val mine = readBack
            val theirs = other.readBack
            return if (mine == null || theirs == null) mine === theirs else mine.contentEquals(theirs)
        }

        override fun hashCode(): Int = 31 * (readBack?.contentHashCode() ?: 0) + oldValueNotSaved.hashCode()

        override fun toString(): String =
            "Done(readBack=${readBack?.size?.let { "$it bytes" } ?: "none"}, oldValueNotSaved=$oldValueNotSaved)"
    }

    /**
     * A safety check stopped the change. Nothing was changed.
     *
     * @property reason The check that stopped the change.
     * @property detail A short technical description for logs. It never contains an identifier.
     */
    public data class Refused(public val reason: RefuseReason, public val detail: String) : ControlResult

    /**
     * The change was attempted and did not complete.
     *
     * @property error A short technical description for logs. It never contains an identifier.
     */
    public data class Failed(public val error: String) : ControlResult

    /** This device or backend does not support the control. */
    public data object Unsupported : ControlResult
}

/**
 * The safety check that refused a change.
 *
 * @since apiLevel 1
 */
public enum class RefuseReason {
    /** The target is not on the allow-list of the device profile. */
    NOT_ALLOW_LISTED,

    /** The target is the IMEI item. No mode can change it. */
    NEVER_TOUCH,

    /** The current value is not the expected previous value. */
    PREV_MISMATCH,

    /** The limit for changes that cause signalling is reached. */
    RATE_LIMITED,

    /** The call has no valid journal transaction. */
    NO_TXN,

    /** The control is not available now, for example because the modem is not ready. */
    NOT_AVAILABLE,
}
