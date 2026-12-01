package dev.nightjar.mast.enforcement.mechanisms.nettype

/**
 * Reads and writes the allowed network types mask of the user reason for one SIM slot.
 *
 * The write does what `cmd phone set-allowed-network-types-for-users -s <slot> <mask>` does, and
 * the read does what the matching get command or `getAllowedNetworkTypesForReason(USER)` does.
 * The root binder invoker implements this port with fixed, validated calls. Only
 * [NetworkTypeController] calls it, always inside a journal transaction.
 *
 * Implementations never throw for a normal failure: they return [MaskReading.Unavailable] or a
 * [MaskWriting] result. The controller still catches exceptions and bounds every call with a
 * timeout.
 */
interface AllowedNetworkTypesPort {
    /** Reads the current user-reason mask of SIM slot [slot] (0 or more). */
    suspend fun readUserMask(slot: Int): MaskReading

    /** Writes [mask] as the user-reason mask of SIM slot [slot]. [mask] is positive. */
    suspend fun writeUserMask(slot: Int, mask: Long): MaskWriting
}

/** The result of [AllowedNetworkTypesPort.readUserMask]. */
sealed interface MaskReading {
    /** The mask was read. [bits] is 0 or more. */
    data class Mask(val bits: Long) : MaskReading {
        init {
            require(bits >= 0L) { "A network type mask cannot be negative." }
        }
    }

    /** The mask could not be read. [reason] is a short technical text for logs. */
    data class Unavailable(val reason: String) : MaskReading
}

/** The result of [AllowedNetworkTypesPort.writeUserMask]. */
sealed interface MaskWriting {
    /** The phone service accepted the mask. */
    data object Done : MaskWriting

    /** The mask was not written, for example because the call was refused before it was sent. */
    data class NotWritten(val reason: String) : MaskWriting

    /** The call may have changed the mask, for example after a timeout once it was sent. */
    data class Uncertain(val detail: String) : MaskWriting
}
