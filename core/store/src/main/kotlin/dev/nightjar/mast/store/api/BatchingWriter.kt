package dev.nightjar.mast.store.api

import kotlinx.coroutines.flow.Flow

/**
 * Queues high-volume inserts and commits them in batches.
 *
 * - One batch is one transaction of at most [MAX_BATCH_ROWS] rows. The writer commits as soon as a
 *   row is queued, with no timer: it takes every queued row, commits them in batches, and repeats
 *   while rows are queued. Rows that arrive during a commit join the next batch, so a busy writer
 *   commits large batches and an idle writer commits one row at once (group commit).
 * - The queue holds at most [QUEUE_CAPACITY] rows. When it is full, the writer drops the oldest
 *   row of the lowest priority present, in the order [Priority.SAMPLE] < [Priority.NEIGHBOUR] <
 *   [Priority.LOCATION] < [Priority.EVENT]. An incoming row of a lower priority than every queued
 *   row is dropped instead.
 * - Each drop is reported on [drops] as a [DroppedInterval].
 */
interface BatchingWriter {

    /** Priority classes, lowest first. A lower class is dropped first on overflow. */
    enum class Priority { SAMPLE, NEIGHBOUR, LOCATION, EVENT }

    /** Queues a row without suspending. Returns false when this row was dropped. */
    fun offer(row: QueuedRow): Boolean

    /** Commits every queued row now and returns when the commit is done. */
    suspend fun flush()

    /** Number of rows queued and not committed. */
    val queued: Int

    /** One element for each overflow, in the order the drops happen. */
    val drops: Flow<DroppedInterval>

    companion object {
        const val MAX_BATCH_ROWS: Int = 500
        const val QUEUE_CAPACITY: Int = 10_000
    }
}

/** Rows dropped by one overflow, all of one priority. */
data class DroppedInterval(
    val priority: BatchingWriter.Priority,
    /** Lowest `tsMs` of the dropped rows. */
    val fromMs: Long,
    /** Highest `tsMs` of the dropped rows. */
    val toMs: Long,
    val count: Int,
)

/** A row the [BatchingWriter] accepts, with its priority class. */
sealed interface QueuedRow {
    val priority: BatchingWriter.Priority
    val tsMs: Long

    data class Event(val row: EventRow) : QueuedRow {
        override val priority: BatchingWriter.Priority get() = BatchingWriter.Priority.EVENT
        override val tsMs: Long get() = row.tsMs
    }

    data class RawFrame(val row: RawFrameRow) : QueuedRow {
        override val priority: BatchingWriter.Priority get() = BatchingWriter.Priority.EVENT
        override val tsMs: Long get() = row.tsMs
    }

    data class Location(val row: LocationFixRow) : QueuedRow {
        override val priority: BatchingWriter.Priority get() = BatchingWriter.Priority.LOCATION
        override val tsMs: Long get() = row.tsMs
    }

    data class Neighbours(val row: NeighbourReportRow) : QueuedRow {
        override val priority: BatchingWriter.Priority get() = BatchingWriter.Priority.NEIGHBOUR
        override val tsMs: Long get() = row.tsMs
    }

    data class SibNeighbours(val row: SibNeighbourListRow) : QueuedRow {
        override val priority: BatchingWriter.Priority get() = BatchingWriter.Priority.NEIGHBOUR
        override val tsMs: Long get() = row.tsMs
    }

    data class Sample(val row: CellSampleRow) : QueuedRow {
        override val priority: BatchingWriter.Priority get() = BatchingWriter.Priority.SAMPLE
        override val tsMs: Long get() = row.tsMs
    }

    data class Sighting(val row: CellSightingRow) : QueuedRow {
        override val priority: BatchingWriter.Priority get() = BatchingWriter.Priority.SAMPLE
        override val tsMs: Long get() = row.tsMs
    }

    data class ModemRate(val row: ModemRateRow) : QueuedRow {
        override val priority: BatchingWriter.Priority get() = BatchingWriter.Priority.SAMPLE
        override val tsMs: Long get() = row.tsMs
    }
}
