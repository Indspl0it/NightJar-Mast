package dev.nightjar.mast.store.recovery

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.store.api.EventRow
import java.io.File

/**
 * The database that recovery rebuilds.
 *
 * The store binds [RoomRecoveryHost]. Tests bind a host that opens a new database instance for
 * each [open].
 */
interface RecoveryHost {
    /** The main database file. Its `-wal`, `-shm` and `-journal` files sit next to it. */
    val databaseFile: File

    /**
     * Closes every connection to [databaseFile]. Returns false when the database cannot be closed
     * now (for example because it is in use and cannot be opened again in this process). Writes
     * fail, and stay queued in the batching writer, until [open] returns.
     */
    suspend fun close(): Boolean

    /**
     * Opens [databaseFile] with the store key and returns the write connection. An empty file gets
     * the schema-v1 tables. A successful open reports `OPEN` to the store health.
     */
    suspend fun open(): SupportSQLiteDatabase

    /** Tells the observers of the tables that rows changed outside the normal write path. */
    suspend fun refresh()
}

/**
 * Opens a rotated corrupt database file with the store key, for salvage only.
 *
 * The connection must not delete or change the file when it finds corruption, and must never
 * make a new key. It is open only while [read] runs.
 */
interface SalvageOpener {
    /** Opens [file], runs [block] on it, closes it and returns the result of [block]. */
    fun <T> read(file: File, block: (SupportSQLiteDatabase) -> T): T
}

/** The result of a ring replay. */
data class RingReplayResult(
    /** The number of events that the bridge sent. */
    val events: Long,
    /** The time of the oldest event sent, in UTC epoch milliseconds, or null when none was sent. */
    val oldestTsMs: Long?,
    /** The number of requested events that the ring no longer holds. */
    val missing: Long,
) {
    init {
        require(events >= 0 && missing >= 0) { "Counts cannot be negative." }
    }
}

/**
 * Asks the bridge to send its ring buffer again, from the oldest sequence it holds.
 *
 * The app binds it over the bridge ring replay request. It maps each event to a store row.
 */
interface RingReplay {
    /** Sends the events, in parts, to [sink], and returns when the last part arrived. */
    suspend fun replayAll(sink: suspend (List<EventRow>) -> Unit): RingReplayResult
}

/** Asks the correlator to score the stored events of a time range again. The app binds it. */
fun interface RescoreRequest {
    suspend fun rescore(fromMs: Long, toMs: Long)
}
