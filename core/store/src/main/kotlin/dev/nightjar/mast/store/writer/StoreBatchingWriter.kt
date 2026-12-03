package dev.nightjar.mast.store.writer

import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.BatchingWriter.Priority
import dev.nightjar.mast.store.api.DroppedInterval
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.StoreHealth
import dev.nightjar.mast.store.crypto.StoreHealthSink
import dev.nightjar.mast.store.crypto.isCorruption
import dev.nightjar.mast.store.crypto.reportSafely
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * A database commit or the writer shutdown did not finish within [timeoutMs]. It is an I/O failure,
 * so a caller that maps I/O failures (for example the export) reports it as a storage failure.
 */
class CommitTimeoutException(val timeoutMs: Long) :
    IOException("The database write did not finish within $timeoutMs ms")

/**
 * A commit ended cancelled while the writer did not cancel it, for example when the database
 * closed under it. It is an I/O failure, never a [kotlinx.coroutines.CancellationException], so a
 * caller of [StoreBatchingWriter.flush] that is still running gets a failure, not a silent cancel.
 */
class CommitCancelledException(cause: Throwable) :
    IOException("The database write ended cancelled", cause)

/**
 * The cause the writer gives with its `OPEN` report after a failure: a commit worked again. It
 * proves that the database takes writes. It does not prove that the database file is sound or that
 * a store secret can be read, so the store health keeps those flags. It is not an error and has no
 * stack trace.
 */
class CommitRecovered : Exception("A database commit worked after a failure") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * The store [BatchingWriter]. It queues rows in memory and commits them through a [BatchCommitter].
 *
 * Batching:
 * - A batch holds at most [batchRows] rows and is one transaction.
 * - Group commit, with no timer: the writer wakes when the first row is queued and commits every
 *   row queued at the start of the cycle, in successive batches. It then starts the next cycle at
 *   once when rows arrived during the commits, and waits for the next row otherwise. A busy writer
 *   so commits large batches; an idle writer commits a single row at once.
 * - A batch takes rows of the highest priority first, oldest first. So [Priority.EVENT] rows reach
 *   the database first when the writer falls behind.
 *
 * Overflow (the queue is limited to [capacity] rows):
 * - A full queue drops the oldest row of the lowest priority present, in the order
 *   [Priority.SAMPLE] < [Priority.NEIGHBOUR] < [Priority.LOCATION] < [Priority.EVENT]. An incoming row
 *   of a lower priority than every queued row is dropped instead, and [offer] returns false.
 * - Drops of one priority since the last report make one [DroppedInterval] (lowest and highest
 *   `tsMs`, row count). The writer publishes the open intervals after each commit cycle, at each
 *   wake-up, and on [flush] and [close].
 * - No interval is lost. [drops] is backed by a buffer of [DROP_BUFFER] intervals that keeps them
 *   until a collector takes them, also when no collector exists yet. When the buffer is full, the
 *   writer keeps at most one open interval per priority and merges new drops into it. Each
 *   interval goes to one collector: the app has one drop collector (the recorder).
 * - [stats] keeps the totals.
 *
 * Database failures:
 * - A failed batch goes back to the front of the queue, so no row is lost. The overflow rules still
 *   apply, so [Priority.EVENT] rows stay while lower rows make room.
 * - A commit that does not finish within [commitTimeoutMs] reports `RECOVERING`, but its rows are
 *   not put back while the transaction can still finish, so no row is ever written twice. The
 *   writer starts no other commit and waits for the real end of that transaction, at most
 *   [stuckTimeoutMs] more. A late success means the rows are written. A late failure puts the rows
 *   back at the front of the queue, in their old order, once.
 * - When the transaction does not end within [stuckTimeoutMs] either, its rows are "in doubt" and
 *   the writer is stuck: it reports `RECOVERING`, starts no commit, and keeps queuing rows with the
 *   normal drop-and-report rules. [flush] then throws [CommitTimeoutException] at once. When the
 *   transaction ends at last, its rows are written (success) or put back (failure), and the writer
 *   goes on. [WriterStats.stuck] shows this state.
 * - The writer reports `CORRUPT` (corrupt file or wrong key) or `RECOVERING` (any other failure, for
 *   example a full disk or a timeout) to the store health. It does not retry by timer: after a
 *   failure it commits again on the first of these events: [batchRows] new rows arrive after the
 *   failure (every offered row counts, also a row the overflow rules drop, so a queue at
 *   [capacity] still reaches the count), [retryNow] is called (the app calls it when the storage is back, for
 *   example when the user unlocks the phone), an in-doubt transaction ends, or another commit (a
 *   [flush]) works. Each event tries once. The first commit that works after a failure reports
 *   `OPEN`.
 * - A batch that breaks a constraint (for example a row for an unknown SIM) is written again one
 *   row at a time. Only the rows that break the constraint are rejected. They are reported on
 *   [drops] and counted in [WriterStats.rejected], never lost without a report. A constraint error
 *   is a data error, so it does not change the store health.
 *
 * Cancellation and shutdown:
 * - The bookkeeping of a batch is never cut by cancellation, so the queue always matches what the
 *   writer knows about the database.
 * - [close] stops the loop, commits every queued row and publishes the open drop intervals. It
 *   waits at most [closeTimeoutMs] plus one [commitTimeoutMs]. Rows it cannot write, and rows in
 *   doubt, are counted in [WriterStats.lostOnClose] and reported on [drops]. A batch of the loop
 *   that is still waiting when close ends is counted the same way when it fails or goes in doubt.
 *   Rows in doubt that the database writes after all are also counted in [WriterStats.committed]. The app calls it
 *   when the process stops recording. After [close], [offer] returns false and reports the row.
 * - When [scope] is cancelled without [close], the writer acts as closed: new rows are refused and
 *   reported. Rows already queued stay queued, and [flush] or [close] still commits them.
 * - Rows queued and not committed when the process is killed or the phone loses power are lost.
 *   Group commit keeps this to the rows that arrived during the commit that was running. Committed rows survive both,
 *   because each batch is a database transaction.
 *
 * [offer] never suspends and is safe from any thread.
 */
class StoreBatchingWriter(
    private val committer: BatchCommitter,
    private val health: StoreHealthSink,
    scope: CoroutineScope,
    private val capacity: Int = BatchingWriter.QUEUE_CAPACITY,
    private val batchRows: Int = BatchingWriter.MAX_BATCH_ROWS,
    private val commitTimeoutMs: Long = COMMIT_TIMEOUT_MS,
    private val closeTimeoutMs: Long = CLOSE_TIMEOUT_MS,
    private val stuckTimeoutMs: Long = STUCK_TIMEOUT_MS,
) : BatchingWriter {

    init {
        require(capacity > 0) { "The queue capacity must be positive" }
        require(batchRows > 0) { "The batch size must be positive" }
        require(commitTimeoutMs > 0) { "The commit timeout must be positive" }
        require(closeTimeoutMs >= commitTimeoutMs) { "The close timeout must not be shorter than the commit timeout" }
        require(stuckTimeoutMs >= commitTimeoutMs) { "The stuck timeout must not be shorter than the commit timeout" }
    }

    /** Totals since the writer was made. */
    data class WriterStats(
        /** Rows written to the database. */
        val committed: Long,
        /** Rows dropped because the queue was full, by priority. */
        val overflowDropped: Map<Priority, Long>,
        /** Rows the database refused because they break a constraint. */
        val rejected: Long,
        /** Rows refused or not written because the writer was closed. */
        val lostOnClose: Long,
        /** Batches that failed for a reason other than a constraint, in-doubt batches included. */
        val failedCommits: Long,
        /** True while a transaction that passed both time limits has not ended. No commit starts. */
        val stuck: Boolean,
    )

    /** A queued row with its arrival number. Inside one priority queue the numbers only grow. */
    private class Entry(val seq: Long, val row: QueuedRow)

    private val lock = Any()

    // Guarded by lock.
    private val queues = Array(Priority.entries.size) { ArrayDeque<Entry>() }
    private var size = 0
    private var lastSeq = 0L
    private var closed = false
    private var finalized = false
    private var healthDegraded = false
    private val pendingDrops = LinkedHashMap<Priority, DropAccumulator>()
    private var committed = 0L
    private val overflowDropped = LongArray(Priority.entries.size)
    private var rejected = 0L
    private var lostOnClose = 0L
    private var failedCommits = 0L

    /** Rows of the transaction that passed both time limits, while it has not ended. */
    private var inDoubt: List<Entry> = emptyList()
    private var stuck = false

    /** True when close counted [inDoubt] as lost, so a late failure is not counted again. */
    private var inDoubtCountedLost = false

    /**
     * Every row offered while the writer is open, queued or dropped by the overflow rules. A row
     * dropped because the queue holds only higher rows still counts, so a stream of sample rows
     * alone reaches a full batch after an outage.
     */
    private var arrivals = 0L

    /**
     * While the loop waits after a failure: the [arrivals] count at which a full batch of new rows
     * has arrived. [Long.MAX_VALUE] when the loop does not wait for it.
     */
    private var retryAtArrival = Long.MAX_VALUE

    /** One commit cycle at a time: the loop, [flush] and [close] never write in parallel. */
    private val commitMutex = Mutex()
    private val closeMutex = Mutex()

    /** Wakes the loop when the first row arrives and when a batch is full. */
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val retryRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Holds published intervals until a collector takes them. */
    private val dropChannel = Channel<DroppedInterval>(DROP_BUFFER)

    override val drops: Flow<DroppedInterval> = dropChannel.receiveAsFlow()

    override val queued: Int get() = synchronized(lock) { size }

    /** A copy of the totals. */
    val stats: WriterStats
        get() = synchronized(lock) {
            WriterStats(
                committed = committed,
                overflowDropped = Priority.entries.associateWith { overflowDropped[it.ordinal] },
                rejected = rejected,
                lostOnClose = lostOnClose,
                failedCommits = failedCommits,
                stuck = stuck,
            )
        }

    /**
     * Runs each commit attempt apart from its caller, so a commit that hangs cannot hold the writer
     * past [commitTimeoutMs]. It does not end with [scope], so [close] still commits after the scope
     * is cancelled.
     */
    private val commitScope = CoroutineScope(scope.coroutineContext.minusKey(Job) + SupervisorJob())

    private val loop: Job = scope.launch { runLoop() }.also { job ->
        // A cancelled scope must not leave a writer that accepts rows nobody commits.
        job.invokeOnCompletion { synchronized(lock) { closed = true } }
    }

    override fun offer(row: QueuedRow): Boolean {
        val accepted: Boolean
        val signal: Boolean
        val refusedAfterClose: Boolean
        synchronized(lock) {
            if (closed) {
                lostOnClose += 1
                recordDropLocked(row)
                accepted = false
                signal = false
                refusedAfterClose = true
            } else {
                if (arrivals < Long.MAX_VALUE) arrivals += 1
                accepted = enqueueLocked(row)
                signal = size == 1 || size >= batchRows || arrivals >= retryAtArrival
                refusedAfterClose = false
            }
        }
        // No loop runs after close, so the report goes out at once.
        if (refusedAfterClose) publishDrops()
        if (signal) wake.trySend(Unit)
        return accepted
    }

    /**
     * Commits every row queued before this call, then returns. Rows that arrive during the flush
     * may wait for the next cycle, so a steady stream of new rows cannot keep the flush running.
     * When a commit fails, the rows stay queued and the failure is thrown.
     */
    override suspend fun flush() {
        val target = synchronized(lock) { lastSeq }
        val failure = commitMutex.withLock { commitUpTo(target, stuckTimeoutMs) }
        publishDrops()
        if (failure != null) throw failure
    }

    /**
     * Stops the loop, commits every queued row and publishes the open drop intervals. It finishes
     * even when the caller is cancelled, and waits at most [closeTimeoutMs] plus one
     * [commitTimeoutMs]. A second call does nothing.
     *
     * When the last commit fails or the wait ends, the rows that are still queued are counted in
     * [WriterStats.lostOnClose], reported on [drops], and the failure is thrown. A batch that is
     * still in flight then is counted the same way if it fails later.
     */
    suspend fun close(): Unit = withContext(NonCancellable) {
        closeMutex.withLock {
            synchronized(lock) { closed = true }
            var failure: Exception? = null
            val finished = withTimeoutOrNull(closeTimeoutMs) {
                loop.cancelAndJoin()
                // An empty queue commits nothing, so a second close only publishes open drops.
                // Close does not wait past the commit timeout: an unfinished batch goes in doubt.
                failure = commitMutex.withLock { commitUpTo(Long.MAX_VALUE, secondWaitMs = 0) }
            }
            if (finished == null && failure == null) failure = CommitTimeoutException(closeTimeoutMs)
            synchronized(lock) {
                finalized = true
                if (failure != null) {
                    for (queue in queues) {
                        for (entry in queue) {
                            lostOnClose += 1
                            recordDropLocked(entry.row)
                        }
                        queue.clear()
                    }
                    size = 0
                }
                if (inDoubt.isNotEmpty() && !inDoubtCountedLost) {
                    for (entry in inDoubt) {
                        lostOnClose += 1
                        recordDropLocked(entry.row)
                    }
                    inDoubtCountedLost = true
                    if (failure == null) failure = CommitTimeoutException(stuckTimeoutMs)
                }
            }
            publishDrops()
            failure?.let { throw it }
        }
    }

    /** Asks for one more commit after a failure, now. It does nothing while commits work. */
    fun retryNow() {
        retryRequested.set(true)
        wake.trySend(Unit)
    }

    private suspend fun runLoop() {
        while (true) {
            awaitRows()
            // This cycle answers every retry request made before it starts.
            retryRequested.set(false)
            val failure = commitMutex.withLock { commitUpTo(synchronized(lock) { lastSeq }, stuckTimeoutMs) }
            publishDrops()
            if (failure != null) awaitRetryEvent()
        }
    }

    private suspend fun awaitRows() {
        while (queued == 0) {
            publishDrops()
            wake.receive()
        }
    }

    /**
     * Waits, with no timer, for a reason to commit again after a failure: a call of [retryNow], the
     * end of an in-doubt transaction, a commit that worked meanwhile (for example a [flush]), or
     * [batchRows] new rows since the failure. New rows are counted as arrivals, not as queue size,
     * so a queue held at [capacity] by the overflow rules still reaches the count. The open drop
     * intervals are published at each wake-up.
     */
    private suspend fun awaitRetryEvent() {
        synchronized(lock) {
            retryAtArrival = if (arrivals > Long.MAX_VALUE - batchRows) Long.MAX_VALUE else arrivals + batchRows
        }
        try {
            while (true) {
                publishDrops()
                wake.receive()
                if (retryRequested.getAndSet(false)) return
                val ready = synchronized(lock) { !healthDegraded || arrivals >= retryAtArrival }
                if (ready) return
            }
        } finally {
            synchronized(lock) { retryAtArrival = Long.MAX_VALUE }
        }
    }

    /**
     * Commits batches until no queued row has an arrival number up to [maxSeq]. Returns the failure
     * that stopped it, or null. Rows of a failed batch are back in the queue. A stuck writer commits
     * nothing and returns [CommitTimeoutException] at once.
     *
     * It ends: each batch removes at least one such row, and new rows get higher numbers.
     */
    private suspend fun commitUpTo(maxSeq: Long, secondWaitMs: Long): Exception? {
        while (true) {
            if (synchronized(lock) { stuck }) return CommitTimeoutException(stuckTimeoutMs)
            val chunk = takeChunk(maxSeq)
            if (chunk.isEmpty()) return null
            val failure = commitChunk(chunk, secondWaitMs)
            if (failure != null) return failure
        }
    }

    /** How one commit attempt ended. */
    private sealed interface Outcome {
        object Done : Outcome

        class Failed(val error: Exception) : Outcome

        /** The transaction passed both time limits. Its rows are held in [inDoubt]. */
        class InDoubt(val error: CommitTimeoutException) : Outcome
    }

    /**
     * Commits one batch. The bookkeeping runs without cancellation, so the queue always matches
     * what the writer knows. Returns the failure, or null when every row is written or rejected for
     * a constraint.
     */
    private suspend fun commitChunk(chunk: List<Entry>, secondWaitMs: Long): Exception? = withContext(NonCancellable) {
        val error = when (val outcome = attemptCommit(chunk, secondWaitMs)) {
            Outcome.Done -> {
                onCommitted(chunk.size)
                return@withContext null
            }
            is Outcome.InDoubt -> return@withContext outcome.error
            is Outcome.Failed -> outcome.error
        }
        if (!isConstraintFailure(error)) {
            onFailed(chunk, error)
            return@withContext error
        }
        if (chunk.size == 1) {
            onRejected(chunk.first())
            return@withContext null
        }
        // Find the rows that break the constraint. Each row is its own transaction here.
        for ((index, entry) in chunk.withIndex()) {
            when (val outcome = attemptCommit(listOf(entry), secondWaitMs)) {
                Outcome.Done -> onCommitted(1)
                is Outcome.InDoubt -> {
                    // Only this row is in doubt. The rows after it never started.
                    putBack(chunk.subList(index + 1, chunk.size))
                    return@withContext outcome.error
                }
                is Outcome.Failed -> if (isConstraintFailure(outcome.error)) {
                    onRejected(entry)
                } else {
                    onFailed(chunk.subList(index, chunk.size), outcome.error)
                    return@withContext outcome.error
                }
            }
        }
        null
    }

    /**
     * Runs one commit apart from its caller. After [commitTimeoutMs] it reports `RECOVERING` and
     * waits [secondWaitMs] more for the real end, because the transaction can still finish. Rows are
     * never put back while their transaction runs. When it has not ended after both limits, its rows
     * go in doubt and the writer is stuck until it ends.
     */
    private suspend fun attemptCommit(entries: List<Entry>, secondWaitMs: Long): Outcome {
        val rows = entries.map { it.row }
        val attempt = commitScope.async { committer.commit(rows) }
        if (withTimeoutOrNull(commitTimeoutMs) { attempt.join() } == null) {
            synchronized(lock) { healthDegraded = true }
            health.reportSafely(StoreHealth.State.RECOVERING, CommitTimeoutException(commitTimeoutMs))
            val ended = secondWaitMs > 0 && withTimeoutOrNull(secondWaitMs) { attempt.join() } != null
            if (!ended) return holdInDoubt(entries, attempt)
        }
        return try {
            attempt.await()
            Outcome.Done
        } catch (e: CancellationException) {
            // The commit runs apart from its caller, so this cancel comes from the committer itself.
            // The batch failed and its rows go back to the queue. It leaves the writer as an I/O
            // failure: a cancellation must never reach a caller that was not cancelled.
            Outcome.Failed(CommitCancelledException(e))
        } catch (e: Exception) {
            Outcome.Failed(e)
        }
    }

    /** Holds [entries] until [attempt] ends, and marks the writer stuck. */
    private fun holdInDoubt(entries: List<Entry>, attempt: Job): Outcome {
        val lostNow = synchronized(lock) {
            failedCommits += 1
            healthDegraded = true
            stuck = true
            inDoubt = entries
            inDoubtCountedLost = finalized
            if (finalized) {
                // Close has ended: count the rows now, they may never be written.
                for (entry in entries) {
                    lostOnClose += 1
                    recordDropLocked(entry.row)
                }
            }
            finalized
        }
        val error = CommitTimeoutException(stuckTimeoutMs)
        health.reportSafely(StoreHealth.State.RECOVERING, error)
        if (lostNow) publishDrops()
        // Registered last: when the attempt has already ended, the handler runs at once.
        attempt.invokeOnCompletion { cause -> resolveInDoubt(cause) }
        return Outcome.InDoubt(error)
    }

    /** The in-doubt transaction ended: count its rows as written, or put them back once. */
    private fun resolveInDoubt(cause: Throwable?) {
        val held: List<Entry>
        val countedLost: Boolean
        synchronized(lock) {
            held = inDoubt
            countedLost = inDoubtCountedLost
            inDoubt = emptyList()
            stuck = false
            inDoubtCountedLost = false
        }
        if (cause == null) {
            onCommitted(held.size)
        } else if (!countedLost) {
            onFailed(held, cause as? Exception ?: Exception(cause))
        }
        // The end of the transaction is the event that lets the writer commit again: try once.
        retryRequested.set(true)
        wake.trySend(Unit)
    }

    /** Puts rows that never started back at the front, or counts them as lost after close. */
    private fun putBack(entries: List<Entry>) {
        if (entries.isEmpty()) return
        val lostNow = synchronized(lock) {
            if (finalized) {
                for (entry in entries) {
                    lostOnClose += 1
                    recordDropLocked(entry.row)
                }
                true
            } else {
                requeueFrontLocked(entries)
                false
            }
        }
        if (lostNow) publishDrops()
    }

    private fun onCommitted(rows: Int) {
        val recovered = synchronized(lock) {
            committed += rows
            val wasDegraded = healthDegraded
            healthDegraded = false
            wasDegraded
        }
        if (recovered) {
            health.reportSafely(StoreHealth.State.OPEN, CommitRecovered())
            // A loop that waits after a failure commits its rows now that the database works.
            wake.trySend(Unit)
        }
    }

    private fun onRejected(entry: Entry) {
        synchronized(lock) {
            rejected += 1
            recordDropLocked(entry.row)
        }
    }

    private fun onFailed(entries: List<Entry>, error: Exception) {
        val lostAfterClose = synchronized(lock) {
            failedCommits += 1
            healthDegraded = true
            if (finalized) {
                // Close has ended: nobody commits these rows any more.
                for (entry in entries) {
                    lostOnClose += 1
                    recordDropLocked(entry.row)
                }
                true
            } else {
                requeueFrontLocked(entries)
                false
            }
        }
        val state = if (isCorruption(error)) StoreHealth.State.CORRUPT else StoreHealth.State.RECOVERING
        health.reportSafely(state, error)
        if (lostAfterClose) publishDrops()
    }

    /**
     * Takes up to [batchRows] rows with an arrival number up to [maxSeq], highest priority first,
     * oldest first inside a priority.
     */
    private fun takeChunk(maxSeq: Long): List<Entry> = synchronized(lock) {
        val chunk = ArrayList<Entry>(batchRows.coerceAtMost(size))
        for (index in queues.indices.reversed()) {
            val queue = queues[index]
            while (chunk.size < batchRows) {
                val head = queue.firstOrNull() ?: break
                if (head.seq > maxSeq) break
                chunk += queue.removeFirst()
            }
        }
        size -= chunk.size
        chunk
    }

    /** Called with the lock held. Returns false when [row] itself was dropped. */
    private fun enqueueLocked(row: QueuedRow): Boolean {
        if (size < capacity) {
            lastSeq += 1
            queues[row.priority.ordinal].addLast(Entry(lastSeq, row))
            size += 1
            return true
        }
        val lowest = lowestQueuedPriorityLocked()
        if (lowest == null || row.priority.ordinal < lowest) {
            overflowDropped[row.priority.ordinal] += 1
            recordDropLocked(row)
            return false
        }
        val victim = queues[lowest].removeFirst()
        overflowDropped[lowest] += 1
        recordDropLocked(victim.row)
        lastSeq += 1
        queues[row.priority.ordinal].addLast(Entry(lastSeq, row))
        return true
    }

    /**
     * Called with the lock held. Puts [entries] back at the front of their queues in their old
     * order, then drops the oldest rows of the lowest priority until the queue fits [capacity] again.
     * The entries were the oldest of their priorities when taken, so each queue stays in arrival
     * order.
     */
    private fun requeueFrontLocked(entries: List<Entry>) {
        for (entry in entries.asReversed()) queues[entry.row.priority.ordinal].addFirst(entry)
        size += entries.size
        while (size > capacity) {
            val lowest = lowestQueuedPriorityLocked() ?: break
            val victim = queues[lowest].removeFirst()
            size -= 1
            overflowDropped[lowest] += 1
            recordDropLocked(victim.row)
        }
    }

    private fun lowestQueuedPriorityLocked(): Int? = queues.indices.firstOrNull { queues[it].isNotEmpty() }

    private fun recordDropLocked(row: QueuedRow) {
        pendingDrops.getOrPut(row.priority) { DropAccumulator(row.tsMs, row.tsMs, 0) }.add(row.tsMs, row.tsMs, 1)
    }

    /**
     * Moves the open intervals into the drop buffer. An interval that does not fit stays open and
     * later drops of its priority merge into it, so nothing is lost and at most one open interval
     * per priority is kept.
     */
    private fun publishDrops() {
        val intervals = synchronized(lock) {
            if (pendingDrops.isEmpty()) return
            val taken = pendingDrops.map { (priority, acc) -> DroppedInterval(priority, acc.fromMs, acc.toMs, acc.count) }
            pendingDrops.clear()
            taken
        }
        val unsent = intervals.filterNot { dropChannel.trySend(it).isSuccess }
        if (unsent.isEmpty()) return
        synchronized(lock) {
            for (interval in unsent) {
                pendingDrops.getOrPut(interval.priority) { DropAccumulator(interval.fromMs, interval.toMs, 0) }
                    .add(interval.fromMs, interval.toMs, interval.count)
            }
        }
    }

    /** The open drop interval of one priority. */
    private class DropAccumulator(var fromMs: Long, var toMs: Long, var count: Int) {
        fun add(otherFromMs: Long, otherToMs: Long, otherCount: Int) {
            if (otherFromMs < fromMs) fromMs = otherFromMs
            if (otherToMs > toMs) toMs = otherToMs
            // The count saturates instead of wrapping. The totals in stats stay exact.
            count = (count.toLong() + otherCount).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }

    companion object {

        /** The longest wait for one commit. A slower commit counts as a failure. */
        const val COMMIT_TIMEOUT_MS: Long = 10_000

        /**
         * The longest extra wait for a commit that passed [COMMIT_TIMEOUT_MS]. After it, the rows of
         * that commit are in doubt and the writer is stuck until the transaction ends.
         */
        const val STUCK_TIMEOUT_MS: Long = 120_000

        /** The longest wait in [close] before the rows still queued count as lost. */
        const val CLOSE_TIMEOUT_MS: Long = 20_000

        /** Published drop intervals kept until a collector takes them. */
        const val DROP_BUFFER: Int = 64

        /** True when [error] or one of its causes says a row breaks a constraint. */
        internal fun isConstraintFailure(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.take(MAX_CAUSES).any { cause ->
                cause.javaClass.simpleName.contains("Constraint") ||
                    cause.message.orEmpty().contains("constraint failed", ignoreCase = true)
            }

        private const val MAX_CAUSES = 16
    }
}
