package dev.nightjar.mast.enforcement.mechanisms.selection

import dev.nightjar.mast.enforcement.mechanisms.rootbinder.SelectionSpec

/** One read of the system selection channels of a SIM. */
sealed interface SelectionReading {
    /** The channels of the SIM. An empty list means that the phone has no limit. */
    data class Specs(val specs: List<SelectionSpec>) : SelectionReading

    /** The channels cannot be read. [reason] is a short technical key. */
    data class Unavailable(val reason: String) : SelectionReading
}

/** How one write of the system selection channels ended. */
sealed interface SelectionWriting {
    /** The phone service took the list. */
    data object Done : SelectionWriting

    /** Nothing was written. [reason] says why. */
    data class NotWritten(val reason: String) : SelectionWriting

    /** The write may have reached the phone service, but there is no sure answer. */
    data class Uncertain(val reason: String) : SelectionWriting
}

/**
 * The system selection channels (allowed bands and channels) of a SIM, as the Android framework
 * keeps them. It is the same on every chipset: the framework passes the list to the modem. The app
 * binds it to the root helper, which holds the privilege that the framework asks for.
 */
interface SelectionChannelsPort {
    /** Reads the channels of the SIM in [slot]. */
    suspend fun read(slot: Int): SelectionReading

    /** Sets the channels of the SIM in [slot] to [specs]. An empty list removes every limit. */
    suspend fun write(slot: Int, specs: List<SelectionSpec>): SelectionWriting
}
