package dev.nightjar.mast.research.livelog.data

import kotlinx.coroutines.flow.Flow

/** The stream that a console line comes from. The order is the order of the filter chips. */
enum class ConsoleSource {
    /** Decoded F3 debug lines. */
    F3,

    /** `0x9E` metadata. */
    META,

    /** QMI indications. */
    QMI,

    /** Normalized events from the event bus. */
    EVENT,
}

/**
 * One line from the bridge, before the console gives it an ID.
 *
 * @property atMs The arrival time, wall clock.
 * @property sim The SIM slot index, or -1 for the whole device.
 * @property text One line of text. It can hold identifiers; the console masks them for display.
 * @property logCode The DIAG log code, when the line has one.
 * @property ssid The F3 subsystem ID, when the line has one.
 */
data class RawConsoleLine(
    val atMs: Long,
    val sim: Int,
    val source: ConsoleSource,
    val text: String,
    val logCode: Int? = null,
    val ssid: Int? = null,
)

/** A console line with its ID. IDs grow by one per line, so they also give the order. */
data class ConsoleLine(
    val id: Long,
    val atMs: Long,
    val sim: Int,
    val source: ConsoleSource,
    val text: String,
    val logCode: Int? = null,
    val ssid: Int? = null,
)

/**
 * The raw bridge streams for the console: F3, META and QMI indications. The bridge client
 * binds it. Collecting the flow subscribes; cancelling the collection ends the subscription.
 */
interface RawConsoleStream {
    fun lines(): Flow<RawConsoleLine>
}

/** The result of "Save last 5 minutes". */
sealed interface SliceResult {
    /** The slice is saved. [name] is a short name for the user. */
    data class Saved(val name: String) : SliceResult

    /** Nothing was recorded in the time span. */
    data object Empty : SliceResult

    /** The save failed. [reason] says why, for the message. */
    data class Failed(val reason: SliceFailure) : SliceResult
}

/** Why "Save last 5 minutes" failed. The message names it. */
enum class SliceFailure {
    /** The recorder does not run, so no slice writer runs. */
    RECORDER_OFF,

    /** The raw modem log is not available on this phone now. */
    RAW_LOG_UNAVAILABLE,

    /** Another slice is being written. */
    BUSY,

    /** The writer did not start the slice for another reason. */
    NOT_STARTED,

    /** The writer did not finish in time. */
    TIMEOUT,

    /** The writer finished but no new slice is listed. */
    NO_SLICE,

    /** The bridge did not give the raw data. */
    BRIDGE,

    /** The slice file could not be written. */
    FILE,

    /** The slice list in the database could not be written. */
    STORE,

    /** The slice ended in a state that the console does not know. */
    UNKNOWN,

    /** This build has no capture controller. */
    NO_CONTROLLER,
}

/** Saves an on-demand slice of the recording. The capture controller binds it. */
interface CaptureSlicer {
    /** Saves the last [minutes] minutes. */
    suspend fun saveLast(minutes: Int): SliceResult
}
