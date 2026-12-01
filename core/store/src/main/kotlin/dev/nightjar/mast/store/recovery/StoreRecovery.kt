package dev.nightjar.mast.store.recovery

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.GapCause
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.StoreHealth
import dev.nightjar.mast.store.crypto.StoreHealthSink
import dev.nightjar.mast.store.crypto.isCorruption
import dev.nightjar.mast.store.crypto.reportSafely
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** The result of one finished recovery. */
data class RecoveryOutcome(
    /** The rotated corrupt file. It is kept. */
    val corruptFileName: String,
    /** What salvage got back, table by table, in salvage order. */
    val salvaged: List<TableSalvage>,
    /** The number of events that the ring replay put back. */
    val replayedEvents: Long,
    /**
     * History was rebuilt from this many minutes before the end of the recovery, or null when no
     * event came back from the ring.
     */
    val rebuiltMinutes: Long?,
    /** The monitoring gap that covers the lost history, or null when nothing was lost. */
    val gapFromMs: Long?,
    val gapToMs: Long?,
    /** False when the ring replay failed or is not available. */
    val replayed: Boolean,
    /** False when the re-score request failed or is not available. */
    val rescored: Boolean,
    val finishedMs: Long,
)

/** The state of database recovery. */
sealed interface RecoveryStatus {
    /** No recovery ran in this process. */
    data object Idle : RecoveryStatus

    /** A recovery runs now. */
    data object Running : RecoveryStatus

    /**
     * The database is in use and cannot be opened again in this process. Recovery runs at the next
     * start, before the database is used.
     */
    data object Deferred : RecoveryStatus

    /** The last recovery finished. The Health screen shows [RecoveryOutcome.rebuiltMinutes]. */
    data class Done(val outcome: RecoveryOutcome) : RecoveryStatus

    /** The last recovery failed. [reason] is a fixed text with no path or identifier. */
    data class Failed(val reason: String) : RecoveryStatus
}

/**
 * Rebuilds the database after SQLCipher reports it as corrupt, on open or during a write.
 *
 * Steps:
 * 1. Close the database ([RecoveryHost.close]). When it cannot be closed now, a marker file is
 *    left and recovery runs at the next start ([RecoveryStatus.Deferred]). At that start the store
 *    moves the corrupt file aside before it builds its database ([PreOpenRotation]), so the
 *    recovery works even when a reader opened the fresh database first.
 * 2. Move the file to `<name>.corrupt-<ts>` ([CorruptFileRotator]). It is never deleted. A move
 *    that the marker records already is not done again.
 * 3. Open a fresh schema-v1 database with the same key ([RecoveryHost.open]), then report
 *    `RECOVERING`. The fresh open reports `OPEN` first, because the store health keeps `CORRUPT`
 *    over a later `RECOVERING`.
 * 4. Salvage the journal, the backups, the policy tables, the SIMs, the baselines and the
 *    incidents from the corrupt file ([TableSalvager]).
 * 5. Ask the bridge to replay its ring from the oldest sequence, and put the events back through
 *    the [BatchingWriter]. Then ask the correlator to re-score them.
 * 6. Write a `monitoring_gaps` row with cause `db_recovery` from the oldest lost event to the
 *    oldest replayed event, and report `OPEN`.
 *
 * Detection and notifications keep running: they never wait for recovery. The batching writer
 * keeps their rows queued while the database is closed and commits them after step 3.
 *
 * Only one recovery runs at a time, and at most [MAX_ATTEMPTS] run in one process, so a database
 * that keeps failing does not loop. A failure of step 5 or 6 leaves the fresh database open and is
 * shown in the outcome.
 */
class StoreRecovery(
    private val host: RecoveryHost,
    private val opener: SalvageOpener,
    private val writer: BatchingWriter,
    private val health: StoreHealthSink,
    private val replay: RingReplay?,
    private val rescore: RescoreRequest?,
    private val dispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val rotator: CorruptFileRotator = CorruptFileRotator(),
    private val salvager: TableSalvager = TableSalvager(),
) {
    private val mutex = Mutex()
    private val mutableStatus = MutableStateFlow<RecoveryStatus>(RecoveryStatus.Idle)
    private var attempts = 0

    /** The state of recovery. */
    val status: StateFlow<RecoveryStatus> = mutableStatus.asStateFlow()

    /** The marker file of a deferred recovery. */
    val pendingMarker: File
        get() = PendingRecoveryMarker.of(host.databaseFile)

    /**
     * Starts recovery when [error] is a corruption error. Other errors (for example a full disk)
     * are temporary, and the batching writer retries them. Returns true when recovery ran.
     */
    suspend fun onError(error: Throwable): Boolean = if (isCorruption(error)) recover() else false

    /**
     * Runs a recovery that an earlier process deferred. Returns true when this call rebuilt the
     * database.
     *
     * Unlike [recover], it waits while another recovery runs, and then checks the marker again. So
     * a caller that reads the database after this call (the store start task, or a deep link that
     * opens first) never reads the fresh database before the salvage finished. It waits on the
     * recovery lock only: a recovery always ends, because each of its steps ends or fails.
     */
    suspend fun recoverPending(): Boolean {
        if (!pendingMarker.exists()) return false
        mutex.lock()
        try {
            if (!pendingMarker.exists()) return false
            return runLocked()
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Runs one recovery. Returns true when the database was rebuilt. Returns false at once when a
     * recovery already runs or the attempts are used up.
     */
    suspend fun recover(): Boolean {
        if (!mutex.tryLock()) return false
        try {
            return runLocked()
        } finally {
            mutex.unlock()
        }
    }

    /** Runs one recovery. The caller holds [mutex]. */
    private suspend fun runLocked(): Boolean {
        if (attempts >= MAX_ATTEMPTS) return false
        attempts++
        mutableStatus.value = RecoveryStatus.Running
        return withContext(dispatcher) { runSteps() }
    }

    private suspend fun runSteps(): Boolean {
        val started = nowMs()
        // A recovery that moved the file records the moved file in the marker: after a failed open
        // here, or before the store built its database ([PreOpenRotation]). That file holds the
        // history, so it is the salvage source. The main path then holds no file or a newer one.
        val recorded = PendingRecoveryMarker.recordedRotation(host.databaseFile)
        val closed = host.close()
        if (!closed && recorded == null) {
            // The corrupt file itself is in use and cannot be moved in this process.
            markPending()
            mutableStatus.value = RecoveryStatus.Deferred
            return false
        }
        // When the database could not close but a move is recorded, the open database is the
        // newer file at the main path. It is used as it is, so rows written to it stay.
        val corrupt = recorded ?: try {
            rotator.rotate(host.databaseFile, started)
        } catch (e: IOException) {
            return fail(REASON_ROTATE, null)
        }
        val firstOpen = openMain()
        val fresh = firstOpen.db ?: run {
            // A newer main file that is closed and corrupt too is moved aside (kept, never
            // deleted), and a new file is made. Any other open error is reported as it is.
            val movable = recorded != null && closed && firstOpen.error?.let(::isCorruption) == true
            if (!movable) return fail(REASON_OPEN, corrupt)
            try {
                rotator.rotate(host.databaseFile, started)
            } catch (e: IOException) {
                return fail(REASON_ROTATE, corrupt)
            }
            openMain().db ?: return fail(REASON_OPEN, corrupt)
        }
        health.reportSafely(StoreHealth.State.RECOVERING, null)
        val (salvaged, oldestLostMs) = try {
            salvage(corrupt, fresh)
        } catch (e: RuntimeException) {
            // The new database failed during the copy. It stays open; the history is rebuilt.
            emptyList<TableSalvage>() to null
        }
        guarded { host.refresh() }
        val replayResult = replayRing()
        val end = nowMs()
        val oldestReplayed = replayResult?.oldestTsMs
        val rescored = rescore != null && replayResult != null && oldestReplayed != null &&
            guarded { rescore.rescore(oldestReplayed, end) }
        val gapTo = oldestReplayed ?: end
        val gapFrom = oldestLostMs ?: (gapTo - UNKNOWN_HISTORY_SPAN_MS).coerceAtLeast(0L)
        val gapWritten = gapFrom < gapTo && guarded { writeGap(fresh, gapFrom, gapTo) }
        clearPending()
        val outcome = RecoveryOutcome(
            corruptFileName = corrupt.name,
            salvaged = salvaged,
            replayedEvents = replayResult?.events ?: 0L,
            rebuiltMinutes = oldestReplayed?.let { ((end - it).coerceAtLeast(0L)) / MINUTE_MS },
            gapFromMs = if (gapWritten) gapFrom else null,
            gapToMs = if (gapWritten) gapTo else null,
            replayed = replayResult != null,
            rescored = rescored,
            finishedMs = end,
        )
        health.reportSafely(StoreHealth.State.OPEN, null)
        mutableStatus.value = RecoveryStatus.Done(outcome)
        return true
    }

    private fun salvage(corrupt: File, fresh: SupportSQLiteDatabase): Pair<List<TableSalvage>, Long?> {
        var opened = false
        return try {
            opener.read(corrupt) { db ->
                opened = true
                salvager.salvage(db, fresh) to salvager.oldestEventMs(db)
            }
        } catch (e: RuntimeException) {
            // Nothing can be read: every table is lost, and the history is rebuilt from the ring.
            // A failure after the open came from the new database, so it is thrown.
            if (opened) throw e
            salvageNothing() to null
        }
    }

    private fun salvageNothing(): List<TableSalvage> =
        TableSalvager.ORDER.map { TableSalvage(it, copied = 0, skipped = 0, complete = false) }

    private suspend fun replayRing(): RingReplayResult? {
        val ring = replay ?: return null
        return try {
            val result = ring.replayAll { rows ->
                for (row in rows) {
                    if (writer.queued >= FLUSH_AT) writer.flush()
                    writer.offer(QueuedRow.Event(row))
                }
            }
            writer.flush()
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun writeGap(db: SupportSQLiteDatabase, fromMs: Long, toMs: Long) {
        db.execSQL(
            "INSERT INTO monitoring_gaps (start_ms, end_ms, cause, sim_id) VALUES (?, ?, ?, NULL)",
            arrayOf<Any?>(fromMs, toMs, GapCause.DB_RECOVERY),
        )
    }

    private inline fun guarded(block: () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    /** The result of one open of the main file: the connection, or the error. */
    private class MainOpen(val db: SupportSQLiteDatabase?, val error: RuntimeException?)

    private suspend fun openMain(): MainOpen = try {
        MainOpen(host.open(), null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        MainOpen(null, e)
    }

    private fun fail(reason: String, rotated: File?): Boolean {
        markPending(rotated)
        mutableStatus.value = RecoveryStatus.Failed(reason)
        return false
    }

    /**
     * Leaves the marker of a deferred recovery. When the file was already rotated, the marker holds
     * the name of the rotated file, so the next run salvages from it.
     */
    private fun markPending(rotated: File? = null) {
        try {
            if (rotated != null) {
                PendingRecoveryMarker.record(host.databaseFile, rotated)
            } else {
                pendingMarker.createNewFile()
            }
        } catch (e: IOException) {
            // The marker only speeds up the next start. Without it, the next open finds the corruption.
        } catch (e: SecurityException) {
            // Same as above.
        }
    }

    private fun clearPending() {
        val marker = pendingMarker
        if (marker.exists() && !marker.delete()) marker.deleteOnExit()
    }

    companion object {
        /** The most recoveries in one process. */
        const val MAX_ATTEMPTS: Int = 3

        /** The suffix of the marker file of a deferred recovery. */
        const val PENDING_SUFFIX: String = PendingRecoveryMarker.SUFFIX

        /** When the start of the lost history cannot be read, the gap covers this span. */
        const val UNKNOWN_HISTORY_SPAN_MS: Long = 30L * 24 * 60 * 60 * 1_000

        /** The writer is flushed when this many rows wait, so replayed events never fill it. */
        const val FLUSH_AT: Int = BatchingWriter.QUEUE_CAPACITY / 2

        const val REASON_ROTATE: String = "rotate_failed"
        const val REASON_OPEN: String = "open_failed"

        private const val MINUTE_MS: Long = 60_000L
    }
}
