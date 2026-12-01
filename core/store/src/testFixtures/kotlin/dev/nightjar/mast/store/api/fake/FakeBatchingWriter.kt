package dev.nightjar.mast.store.api.fake

import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.DroppedInterval
import dev.nightjar.mast.store.api.QueuedRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * In-memory [BatchingWriter] that commits into a [FakeDatabase].
 *
 * - A batch commits as soon as the queue holds [batchRows] rows, and on [flush].
 * - When a [scope] is given, the first queued row also starts one commit task in that scope (group
 *   commit: the task commits every row that is queued when it runs). There is no timer. Under
 *   `runTest` the task runs when the test scheduler runs.
 * - [holdCommits] simulates a slow database: while it is true, only [flush] commits, so the queue
 *   fills and overflow can be tested.
 *
 * Each overflow drops one row and emits one [DroppedInterval] with a count of 1.
 */
class FakeBatchingWriter(
    private val db: FakeDatabase = FakeDatabase(),
    private val capacity: Int = BatchingWriter.QUEUE_CAPACITY,
    private val batchRows: Int = BatchingWriter.MAX_BATCH_ROWS,
    private val scope: CoroutineScope? = null,
) : BatchingWriter {
    private val lock = Any()
    private val queue = ArrayList<QueuedRow>()
    private val dropFlow = MutableSharedFlow<DroppedInterval>(
        extraBufferCapacity = DROP_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val dropLog = ArrayList<DroppedInterval>()
    private var commits = 0

    /** While true, only [flush] commits. */
    @Volatile
    var holdCommits: Boolean = false

    /** True while a commit task of the [scope] waits to run. */
    private var taskPending = false

    init {
        require(capacity > 0 && batchRows > 0) { "Capacity and batch size must be positive" }
    }

    override val queued: Int get() = synchronized(lock) { queue.size }

    override val drops: Flow<DroppedInterval> = dropFlow.asSharedFlow()

    /** Every drop so far, in order. */
    val droppedIntervals: List<DroppedInterval> get() = synchronized(lock) { dropLog.toList() }

    /** Number of committed batches so far. */
    val commitCount: Int get() = synchronized(lock) { commits }

    override fun offer(row: QueuedRow): Boolean {
        val accepted: Boolean
        val full: Boolean
        synchronized(lock) {
            accepted = if (queue.size < capacity) {
                queue += row
                true
            } else {
                overflow(row)
            }
            full = queue.size >= batchRows
        }
        if (full && !holdCommits) commitQueued() else startTask()
        return accepted
    }

    /** Starts one commit task in the scope when none waits. It commits every queued row when it runs. */
    private fun startTask() {
        val scope = scope ?: return
        synchronized(lock) {
            if (taskPending || queue.isEmpty()) return
            taskPending = true
        }
        scope.launch {
            synchronized(lock) { taskPending = false }
            if (!holdCommits) commitQueued()
        }
    }

    /** Called with the lock held and a full queue. Returns true when [row] was queued. */
    private fun overflow(row: QueuedRow): Boolean {
        val lowest = queue.minOf { it.priority }
        if (row.priority < lowest) {
            report(row)
            return false
        }
        val victim = queue.indexOfFirst { it.priority == lowest }
        report(queue.removeAt(victim))
        queue += row
        return true
    }

    private fun report(row: QueuedRow) {
        val interval = DroppedInterval(row.priority, row.tsMs, row.tsMs, 1)
        dropLog += interval
        dropFlow.tryEmit(interval)
    }

    override suspend fun flush() {
        commitQueued()
    }

    private fun commitQueued() {
        val batch = synchronized(lock) {
            val taken = queue.toList()
            queue.clear()
            taken
        }
        if (batch.isEmpty()) return
        db.write { commit(batch) }
        synchronized(lock) { commits += 1 }
    }

    private fun Tables.commit(batch: List<QueuedRow>) {
        batch.forEach { queued ->
            when (queued) {
                is QueuedRow.Event -> insertEventsInto(listOf(queued.row))
                is QueuedRow.RawFrame -> insertFramesInto(listOf(queued.row))
                is QueuedRow.Location -> insertFixesInto(listOf(queued.row))
                is QueuedRow.Neighbours -> insertNeighbourReportsInto(listOf(queued.row))
                is QueuedRow.SibNeighbours -> insertSibListsInto(listOf(queued.row))
                is QueuedRow.Sample -> insertSamplesInto(listOf(queued.row))
                is QueuedRow.Sighting -> insertSightingsInto(listOf(queued.row))
                is QueuedRow.ModemRate -> upsertRatesInto(listOf(queued.row))
            }
        }
    }

    private companion object {
        const val DROP_BUFFER = 1_024
    }
}
