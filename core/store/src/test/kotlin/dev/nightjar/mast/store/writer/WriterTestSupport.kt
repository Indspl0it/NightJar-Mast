package dev.nightjar.mast.store.writer

import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.event
import dev.nightjar.mast.store.api.fix
import dev.nightjar.mast.store.api.neighbours
import dev.nightjar.mast.store.api.sample
import kotlinx.coroutines.CompletableDeferred

// Synthetic rows for the writer tests. Test network 001-01 only, no real identifiers.

internal fun eventRow(tsMs: Long, seq: Long = tsMs): QueuedRow = QueuedRow.Event(event(seq = seq, tsMs = tsMs))

internal fun locationRow(tsMs: Long): QueuedRow = QueuedRow.Location(fix(tsMs))

internal fun neighbourRow(tsMs: Long, simId: Long = 1): QueuedRow = QueuedRow.Neighbours(neighbours(tsMs, simId))

internal fun sampleRow(tsMs: Long, simId: Long = 1): QueuedRow = QueuedRow.Sample(sample(tsMs, simId))

/** Stands in for the SQLite constraint exception, which is an Android class. */
internal class FakeConstraintException : Exception("FOREIGN KEY constraint failed")

/**
 * A [BatchCommitter] that keeps every committed batch in order.
 *
 * - While [failure] is set, every commit throws the exception it makes and keeps nothing.
 * - A batch that holds a row matching [rejectIf] throws [FakeConstraintException] and keeps nothing,
 *   like a transaction that rolls back.
 * - While [gate] is set, a commit waits for it first, so a test can hold a commit in flight.
 */
internal class RecordingCommitter(private val clock: () -> Long = { 0L }) : BatchCommitter {
    private val lock = Any()
    private val batchList = ArrayList<List<QueuedRow>>()
    private val timeList = ArrayList<Long>()
    private var attemptCount = 0

    @Volatile var failure: (() -> Exception)? = null

    @Volatile var rejectIf: (QueuedRow) -> Boolean = { false }

    @Volatile var gate: CompletableDeferred<Unit>? = null

    val batches: List<List<QueuedRow>> get() = synchronized(lock) { batchList.toList() }

    /** Virtual time of each committed batch. */
    val commitTimes: List<Long> get() = synchronized(lock) { timeList.toList() }

    val committedRows: List<QueuedRow> get() = batches.flatten()

    /** Commit calls, failed ones included. */
    val attempts: Int get() = synchronized(lock) { attemptCount }

    override suspend fun commit(batch: List<QueuedRow>) {
        synchronized(lock) { attemptCount += 1 }
        gate?.await()
        failure?.let { throw it() }
        if (batch.any(rejectIf)) throw FakeConstraintException()
        synchronized(lock) {
            batchList += batch.toList()
            timeList += clock()
        }
    }
}
