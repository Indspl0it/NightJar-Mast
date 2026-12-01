package dev.nightjar.mast.store.writer

import app.cash.turbine.test
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.BatchingWriter.Priority
import dev.nightjar.mast.store.api.DroppedInterval
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.StoreHealth
import dev.nightjar.mast.store.crypto.RecordingHealthSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StoreBatchingWriterTest {

    private val health = RecordingHealthSink()

    private fun TestScope.newCommitter() = RecordingCommitter { testScheduler.currentTime }

    private fun TestScope.newWriter(
        committer: RecordingCommitter,
        capacity: Int = BatchingWriter.QUEUE_CAPACITY,
        batchRows: Int = BatchingWriter.MAX_BATCH_ROWS,
        scope: CoroutineScope = backgroundScope,
    ) = StoreBatchingWriter(
        committer,
        health,
        scope,
        capacity = capacity,
        batchRows = batchRows,
    )

    // Group commit: no timer, at most 500 rows in one transaction.

    @Test
    fun aSmallBatchCommitsAtOnceInOneTransaction() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        repeat(3) { writer.offer(eventRow(tsMs = it.toLong())) }
        runCurrent()
        assertEquals(listOf(3), committer.batches.map { it.size })
        assertEquals(listOf(0L), committer.commitTimes)
        assertEquals(0, writer.queued)
    }

    @Test
    fun rowsThatArriveDuringACommitJoinTheNextTransaction() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        val gate = CompletableDeferred<Unit>()
        committer.gate = gate
        writer.offer(eventRow(tsMs = 1))
        runCurrent()
        assertEquals(1, committer.attempts)

        repeat(4) { writer.offer(eventRow(tsMs = 10L + it)) }
        committer.gate = null
        gate.complete(Unit)
        runCurrent()

        assertEquals(listOf(1, 4), committer.batches.map { it.size })
        assertEquals(0, writer.queued)
    }

    @Test
    fun fiveHundredRowsCommitAtOnceInOneTransaction() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        repeat(BatchingWriter.MAX_BATCH_ROWS) { writer.offer(sampleRow(tsMs = it.toLong())) }
        runCurrent()
        assertEquals(listOf(500), committer.batches.map { it.size })
        assertEquals(listOf(0L), committer.commitTimes)
    }

    @Test
    fun noTransactionHoldsMoreThanFiveHundredRows() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        repeat(1_250) { writer.offer(sampleRow(tsMs = it.toLong())) }
        runCurrent()
        assertEquals(listOf(500, 500, 250), committer.batches.map { it.size })
        assertEquals(1_250, committer.committedRows.size)
    }

    @Test
    fun anEmptyQueueNeverCommits() = runTest {
        val committer = newCommitter()
        newWriter(committer)
        advanceTimeBy(10_000)
        assertEquals(0, committer.attempts)
    }

    @Test
    fun oneThousandRowsPerSecondForSixtySecondsAreAllCommittedWithoutDrops() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        var ts = 0L
        repeat(600) {
            repeat(100) { writer.offer(sampleRow(tsMs = ts++)) }
            advanceTimeBy(100)
        }
        runCurrent()

        assertEquals(60_000, committer.committedRows.size)
        assertEquals(0, writer.queued)
        assertTrue(committer.batches.all { it.size <= 500 })
        assertTrue(writer.stats.overflowDropped.values.all { it == 0L })
        val gaps = committer.commitTimes.zipWithNext { a, b -> b - a }
        assertTrue(gaps.all { it <= 1_000 }, "a commit follows each burst of rows at once")
    }

    @Test
    fun aBatchTakesTheHighestPriorityFirst() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, batchRows = 2)
        writer.offer(sampleRow(tsMs = 1))
        writer.offer(locationRow(tsMs = 2))
        writer.offer(eventRow(tsMs = 3))
        writer.flush()
        assertEquals(
            listOf(listOf(Priority.EVENT, Priority.LOCATION), listOf(Priority.SAMPLE)),
            committer.batches.map { batch -> batch.map { it.priority } },
        )
    }

    // Flush

    @Test
    fun flushCommitsEveryQueuedRowAtOnce() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        repeat(3) { writer.offer(eventRow(tsMs = it.toLong())) }
        writer.flush()
        assertEquals(3, committer.committedRows.size)
        assertEquals(listOf(0L), committer.commitTimes)
        assertEquals(0, writer.queued)
        assertEquals(3L, writer.stats.committed)
    }

    @Test
    fun flushOfAnEmptyQueueCommitsNothing() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        writer.flush()
        assertEquals(0, committer.attempts)
    }

    @Test
    fun flushCommitsEveryRowQueuedBeforeItEvenWhenEventsArriveDuringIt() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, batchRows = 2)
        writer.offer(sampleRow(tsMs = 1))
        writer.offer(sampleRow(tsMs = 2))
        writer.offer(sampleRow(tsMs = 3))
        val gate = CompletableDeferred<Unit>()
        committer.gate = gate
        val flushing = async { writer.flush() }
        runCurrent()
        assertEquals(1, committer.attempts, "the first batch of the flush is in flight")

        // Higher priority rows arrive during the flush. They must not push out the older sample.
        repeat(5) { writer.offer(eventRow(tsMs = 10L + it)) }
        committer.gate = null
        gate.complete(Unit)
        flushing.await()

        val batches = committer.batches.map { batch -> batch.map { it.tsMs } }
        assertEquals(listOf(listOf(1L, 2L), listOf(3L)), batches.take(2))
        assertTrue(committer.committedRows.map { it.tsMs }.containsAll(listOf(1L, 2L, 3L)))
    }

    @Test
    fun aFailedFlushThrowsAndKeepsTheRowsQueued() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        committer.failure = { IOException("disk I/O error") }
        writer.offer(eventRow(tsMs = 1))
        writer.offer(eventRow(tsMs = 2))
        assertFailsWith<IOException> { writer.flush() }
        assertEquals(2, writer.queued)

        committer.failure = null
        writer.flush()
        assertEquals(listOf(1L, 2L), committer.committedRows.map { it.tsMs })
    }

    // Overflow: bounded queue, drop order SAMPLE < NEIGHBOUR < LOCATION < EVENT.

    @Test
    fun aFullQueueDropsTheLowestPriorityFirst() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, capacity = 4)
        writer.offer(eventRow(tsMs = 1))
        writer.offer(locationRow(tsMs = 2))
        writer.offer(neighbourRow(tsMs = 3))
        writer.offer(sampleRow(tsMs = 4))

        assertTrue(writer.offer(eventRow(tsMs = 5)))
        assertEquals(1L, writer.stats.overflowDropped.getValue(Priority.SAMPLE))
        assertTrue(writer.offer(eventRow(tsMs = 6)))
        assertEquals(1L, writer.stats.overflowDropped.getValue(Priority.NEIGHBOUR))
        assertTrue(writer.offer(eventRow(tsMs = 7)))
        assertEquals(1L, writer.stats.overflowDropped.getValue(Priority.LOCATION))
        assertEquals(4, writer.queued)

        writer.flush()
        assertEquals(listOf(1L, 5L, 6L, 7L), committer.committedRows.map { it.tsMs })
        assertTrue(committer.committedRows.all { it.priority == Priority.EVENT })
    }

    @Test
    fun aQueueOfOnlyEventsDropsItsOldestEvent() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, capacity = 2)
        writer.offer(eventRow(tsMs = 1))
        writer.offer(eventRow(tsMs = 2))
        assertTrue(writer.offer(eventRow(tsMs = 3)))
        writer.flush()
        assertEquals(listOf(2L, 3L), committer.committedRows.map { it.tsMs })
        assertEquals(1L, writer.stats.overflowDropped.getValue(Priority.EVENT))
    }

    @Test
    fun anIncomingRowBelowEveryQueuedRowIsDroppedAndRefused() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, capacity = 2)
        writer.offer(eventRow(tsMs = 1))
        writer.offer(locationRow(tsMs = 2))
        assertFalse(writer.offer(sampleRow(tsMs = 3)))
        assertEquals(2, writer.queued)
        assertEquals(1L, writer.stats.overflowDropped.getValue(Priority.SAMPLE))
    }

    @Test
    fun theQueueHoldsAtMostTenThousandRows() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        writer.offer(sampleRow(tsMs = 0))
        for (i in 1 until BatchingWriter.QUEUE_CAPACITY) writer.offer(eventRow(tsMs = i.toLong()))
        assertEquals(10_000, writer.queued)

        assertTrue(writer.offer(eventRow(tsMs = 20_000)))
        assertEquals(10_000, writer.queued)
        assertEquals(1L, writer.stats.overflowDropped.getValue(Priority.SAMPLE))
        assertEquals(0L, writer.stats.overflowDropped.getValue(Priority.EVENT))
    }

    @Test
    fun dropsOfOnePriorityAreReportedAsOneInterval() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, capacity = 1)
        writer.drops.test {
            writer.offer(eventRow(tsMs = 5))
            writer.offer(sampleRow(tsMs = 30))
            writer.offer(sampleRow(tsMs = 10))
            writer.offer(locationRow(tsMs = 15))
            writer.offer(sampleRow(tsMs = 20))
            writer.flush()
            assertEquals(DroppedInterval(Priority.SAMPLE, fromMs = 10, toMs = 30, count = 3), awaitItem())
            assertEquals(DroppedInterval(Priority.LOCATION, fromMs = 15, toMs = 15, count = 1), awaitItem())

            // A new drop after a report starts a new interval.
            writer.offer(eventRow(tsMs = 40))
            writer.offer(sampleRow(tsMs = 50))
            writer.flush()
            assertEquals(DroppedInterval(Priority.SAMPLE, fromMs = 50, toMs = 50, count = 1), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun dropsAreReportedAfterTheCommitCycleWithoutAFlush() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, capacity = 1)
        writer.drops.test {
            writer.offer(eventRow(tsMs = 1))
            writer.offer(sampleRow(tsMs = 2))
            advanceTimeBy(1_001)
            assertEquals(DroppedInterval(Priority.SAMPLE, 2, 2, 1), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun dropsWaitForACollectorThatStartsLater() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, capacity = 1)
        writer.offer(eventRow(tsMs = 1))
        writer.offer(sampleRow(tsMs = 2))
        writer.flush() // published while nobody collects

        writer.drops.test {
            assertEquals(DroppedInterval(Priority.SAMPLE, 2, 2, 1), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aFullDropBufferMergesNewDropsAndLosesNone() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, capacity = 1)
        val cycles = StoreBatchingWriter.DROP_BUFFER + 6
        repeat(cycles) { i ->
            writer.offer(eventRow(tsMs = 1_000L + i))
            writer.offer(sampleRow(tsMs = i.toLong())) // dropped: lower than the queued event
            writer.flush()
        }

        writer.drops.test {
            repeat(StoreBatchingWriter.DROP_BUFFER) { i ->
                assertEquals(DroppedInterval(Priority.SAMPLE, i.toLong(), i.toLong(), 1), awaitItem())
            }
            writer.flush() // publishes the merged interval now that the buffer has room
            val first = StoreBatchingWriter.DROP_BUFFER.toLong()
            assertEquals(DroppedInterval(Priority.SAMPLE, first, first + 5, 6), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(cycles.toLong(), writer.stats.overflowDropped.getValue(Priority.SAMPLE))
    }

    // Database failures

    @Test
    fun aCommitThatSucceedsAfterItsTimeoutIsNotWrittenTwice() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        val gate = CompletableDeferred<Unit>()
        committer.gate = gate
        writer.offer(eventRow(tsMs = 1))
        writer.offer(eventRow(tsMs = 2))
        runCurrent()

        advanceTimeBy(StoreBatchingWriter.COMMIT_TIMEOUT_MS + 1)
        assertEquals(listOf(StoreHealth.State.RECOVERING), health.states())
        assertEquals(0, writer.queued, "the rows are not put back while their transaction runs")
        assertEquals(1, committer.attempts, "no other commit starts")

        committer.gate = null
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(1L, 2L), committer.committedRows.map { it.tsMs })
        assertEquals(1, committer.attempts)
        assertEquals(0, writer.queued)
        assertEquals(listOf(StoreHealth.State.RECOVERING, StoreHealth.State.OPEN), health.states())
    }

    @Test
    fun aCommitThatFailsAfterItsTimeoutIsPutBackOnce() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        val gate = CompletableDeferred<Unit>()
        committer.gate = gate
        writer.offer(eventRow(tsMs = 1))
        writer.offer(eventRow(tsMs = 2))
        runCurrent()

        advanceTimeBy(StoreBatchingWriter.COMMIT_TIMEOUT_MS + 1)
        assertEquals(0, writer.queued)
        committer.failure = { IOException("disk I/O error") }
        committer.gate = null
        gate.complete(Unit)
        runCurrent()
        assertEquals(2, writer.queued, "the rows are back once")
        assertEquals(1L, writer.stats.failedCommits)

        committer.failure = null
        writer.flush()
        assertEquals(listOf(1L, 2L), committer.committedRows.map { it.tsMs })
        assertEquals(2, committer.attempts)
    }

    @Test
    fun aCommitThatNeverEndsLeavesTheWriterStuckUntilItEnds() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        val gate = CompletableDeferred<Unit>()
        committer.gate = gate
        writer.offer(eventRow(tsMs = 1))
        writer.offer(eventRow(tsMs = 2))
        runCurrent()

        advanceTimeBy(StoreBatchingWriter.COMMIT_TIMEOUT_MS + StoreBatchingWriter.STUCK_TIMEOUT_MS + 1)
        assertTrue(writer.stats.stuck)
        assertEquals(0, writer.queued, "rows in doubt are never put back")

        // Stuck: rows still queue with the normal rules, and no commit starts.
        writer.offer(eventRow(tsMs = 3))
        assertEquals(1, writer.queued)
        assertFailsWith<CommitTimeoutException> { writer.flush() }
        assertEquals(1, committer.attempts)

        // The transaction ends at last and wrote its rows: they count as written, once.
        committer.gate = null
        gate.complete(Unit)
        runCurrent()
        assertFalse(writer.stats.stuck)
        writer.flush()
        assertEquals(listOf(1L, 2L, 3L), committer.committedRows.map { it.tsMs })
        assertEquals(3L, writer.stats.committed)
        assertEquals(2, committer.attempts)
    }

    @Test
    fun aStuckCommitThatFailsAtLastIsPutBackInFrontOnce() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        val gate = CompletableDeferred<Unit>()
        committer.gate = gate
        writer.offer(eventRow(tsMs = 1))
        writer.offer(eventRow(tsMs = 2))
        runCurrent()
        advanceTimeBy(StoreBatchingWriter.COMMIT_TIMEOUT_MS + StoreBatchingWriter.STUCK_TIMEOUT_MS + 1)
        assertTrue(writer.stats.stuck)
        writer.offer(eventRow(tsMs = 3))

        committer.failure = { IOException("disk I/O error") }
        committer.gate = null
        gate.complete(Unit)
        runCurrent()
        assertFalse(writer.stats.stuck)
        assertEquals(3, writer.queued)

        committer.failure = null
        writer.flush()
        assertEquals(listOf(1L, 2L, 3L), committer.committedRows.map { it.tsMs })
    }

    @Test
    fun aFailedCommitKeepsTheRowsReportsRecoveringAndWaitsForARetryEvent() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        committer.failure = { IOException("disk I/O error") }
        repeat(3) { writer.offer(eventRow(tsMs = it.toLong())) }
        runCurrent()

        advanceTimeBy(1_001) // the first attempt ran at once
        assertEquals(1, committer.attempts)
        assertEquals(3, writer.queued)
        assertEquals(listOf(StoreHealth.State.RECOVERING), health.states())

        // No timer commits again, however long it takes.
        advanceTimeBy(3_600_000)
        assertEquals(1, committer.attempts)

        committer.failure = null
        writer.retryNow()
        runCurrent()
        assertEquals(3, committer.committedRows.size)
        assertEquals(0, writer.queued)
        assertEquals(listOf(StoreHealth.State.RECOVERING, StoreHealth.State.OPEN), health.states())
    }

    @Test
    fun aFullBatchOfNewRowsCommitsAgainAfterAFailure() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, batchRows = 5)
        committer.failure = { IOException("disk I/O error") }
        writer.offer(eventRow(tsMs = 1))
        advanceTimeBy(1_001)
        assertEquals(1, committer.attempts)

        // Fewer new rows than one batch: no attempt.
        repeat(3) { writer.offer(eventRow(tsMs = 10L + it)) }
        runCurrent()
        assertEquals(1, committer.attempts)

        // A full batch of new rows on top of the failed row: one more attempt.
        committer.failure = null
        repeat(2) { writer.offer(eventRow(tsMs = 20L + it)) }
        runCurrent()
        assertEquals(6, committer.committedRows.size)
    }

    @Test
    fun aFailureNearAFullQueueCommitsAgainAfterAFullBatchOfArrivals() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, capacity = 10, batchRows = 5)
        committer.failure = { IOException("disk I/O error") }
        repeat(8) { writer.offer(sampleRow(tsMs = it.toLong())) }
        runCurrent()
        assertEquals(1, committer.attempts)
        assertEquals(8, writer.queued)

        // The store works again. The queue cannot grow past ten rows, so new rows are counted as
        // arrivals: four are not a full batch yet.
        committer.failure = null
        repeat(4) { writer.offer(sampleRow(tsMs = 100L + it)) }
        runCurrent()
        assertEquals(1, committer.attempts)
        assertEquals(10, writer.queued)

        // The fifth arrival makes a full batch: one attempt, and every queued row is written.
        writer.offer(sampleRow(tsMs = 200))
        runCurrent()
        assertEquals(0, writer.queued)
        assertEquals(10, committer.committedRows.size)
        assertEquals(3L, writer.stats.overflowDropped.getValue(Priority.SAMPLE))

        // The writer is back to normal: a single new row commits at once, with no drop.
        writer.offer(sampleRow(tsMs = 300))
        runCurrent()
        assertEquals(11, committer.committedRows.size)
        assertEquals(3L, writer.stats.overflowDropped.getValue(Priority.SAMPLE))
    }

    @Test
    fun droppedSampleRowsCountAsArrivalsAfterAFailure() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, capacity = 4, batchRows = 3)
        committer.failure = { IOException("disk I/O error") }
        repeat(4) { writer.offer(eventRow(tsMs = it.toLong())) }
        runCurrent()
        assertEquals(1, committer.attempts)
        assertEquals(4, writer.queued)

        // The queue holds only events, so every sample row is dropped. Two are not a full batch.
        committer.failure = null
        repeat(2) { assertFalse(writer.offer(sampleRow(tsMs = 100L + it))) }
        runCurrent()
        assertEquals(1, committer.attempts)

        // The third dropped sample makes a full batch of arrivals: the retry fires.
        assertFalse(writer.offer(sampleRow(tsMs = 200)))
        runCurrent()
        assertEquals(listOf(0L, 1L, 2L, 3L), committer.committedRows.map { it.tsMs })
        assertEquals(0, writer.queued)
        assertEquals(3L, writer.stats.overflowDropped.getValue(Priority.SAMPLE))
    }

    @Test
    fun theEndOfAStuckTransactionThatFailedTriesOnceMore() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        val gate = CompletableDeferred<Unit>()
        committer.gate = gate
        writer.offer(eventRow(tsMs = 1))
        writer.offer(eventRow(tsMs = 2))
        runCurrent()
        advanceTimeBy(StoreBatchingWriter.COMMIT_TIMEOUT_MS + StoreBatchingWriter.STUCK_TIMEOUT_MS + 1)
        assertTrue(writer.stats.stuck)

        // The held transaction fails at last. Only that one commit fails.
        committer.failure = {
            committer.failure = null
            IOException("disk I/O error")
        }
        committer.gate = null
        gate.complete(Unit)
        runCurrent()

        // No retryNow, no flush and no new rows: the end of the transaction is the event.
        assertFalse(writer.stats.stuck)
        assertEquals(0, writer.queued)
        assertEquals(listOf(1L, 2L), committer.committedRows.map { it.tsMs })
        assertEquals(2, committer.attempts)
        assertEquals(StoreHealth.State.OPEN, health.states().last())
    }

    @Test
    fun aFlushThatWorksAfterAFailureReturnsTheWriterToNormal() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, batchRows = 5)
        committer.failure = { IOException("disk I/O error") }
        writer.offer(eventRow(tsMs = 1))
        runCurrent()
        assertEquals(1, committer.attempts)

        committer.failure = null
        writer.flush()
        runCurrent()
        assertEquals(listOf(1L), committer.committedRows.map { it.tsMs })

        // The loop no longer waits for a full batch: one new row commits at once.
        writer.offer(eventRow(tsMs = 2))
        runCurrent()
        assertEquals(listOf(1L, 2L), committer.committedRows.map { it.tsMs })
        assertEquals(0, writer.queued)
    }

    @Test
    fun aCorruptDatabaseIsReportedAsCorrupt() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        committer.failure = { IllegalStateException("database disk image is malformed") }
        writer.offer(eventRow(tsMs = 1))
        assertFailsWith<IllegalStateException> { writer.flush() }
        assertEquals(listOf(StoreHealth.State.CORRUPT), health.states())
        assertEquals(1, writer.queued)
    }

    @Test
    fun whileTheDatabaseFailsEventsStayAndSamplesMakeRoom() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, capacity = 4)
        committer.failure = { IOException("disk I/O error") }
        writer.offer(eventRow(tsMs = 1))
        writer.offer(eventRow(tsMs = 2))
        writer.offer(sampleRow(tsMs = 3))
        writer.offer(sampleRow(tsMs = 4))
        assertFailsWith<IOException> { writer.flush() }

        assertTrue(writer.offer(eventRow(tsMs = 5)))
        assertTrue(writer.offer(eventRow(tsMs = 6)))
        assertEquals(2L, writer.stats.overflowDropped.getValue(Priority.SAMPLE))

        committer.failure = null
        writer.flush()
        assertEquals(listOf(1L, 2L, 5L, 6L), committer.committedRows.map { it.tsMs })
    }

    @Test
    fun rowsOfAFailedBatchGoBackInFrontAndTheQueueStaysBounded() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer, capacity = 4)
        val gate = CompletableDeferred<Unit>()
        committer.gate = gate
        repeat(4) { writer.offer(eventRow(tsMs = it.toLong())) }
        runCurrent()
        // The batch of 4 events is in flight.
        assertEquals(1, committer.attempts)
        assertEquals(0, writer.queued)

        repeat(4) { writer.offer(sampleRow(tsMs = 10L + it)) }
        committer.failure = { IOException("disk I/O error") }
        committer.gate = null
        gate.complete(Unit)
        runCurrent()

        assertEquals(4, writer.queued)
        assertEquals(4L, writer.stats.overflowDropped.getValue(Priority.SAMPLE))
        committer.failure = null
        writer.flush()
        assertEquals(listOf(0L, 1L, 2L, 3L), committer.committedRows.map { it.tsMs })
    }

    @Test
    fun aConstraintFailureRejectsOnlyTheBadRowAndReportsIt() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        committer.rejectIf = { it is QueuedRow.Sample && it.row.simId == 99L }
        writer.drops.test {
            writer.offer(eventRow(tsMs = 1))
            writer.offer(sampleRow(tsMs = 2, simId = 99))
            writer.offer(sampleRow(tsMs = 3, simId = 1))
            writer.flush()

            assertEquals(listOf(1L, 3L), committer.committedRows.map { it.tsMs })
            assertEquals(DroppedInterval(Priority.SAMPLE, 2, 2, 1), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(1L, writer.stats.rejected)
        assertEquals(2L, writer.stats.committed)
        assertEquals(0, writer.queued)
        assertTrue(health.states().isEmpty(), "a data error does not change the store health")
    }

    @Test
    fun aSingleRowThatBreaksAConstraintIsRejectedOnce() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        committer.rejectIf = { true }
        writer.offer(sampleRow(tsMs = 1))
        writer.flush()
        assertEquals(1, committer.attempts)
        assertEquals(1L, writer.stats.rejected)
        assertEquals(0, writer.queued)
    }

    // Cancellation and shutdown

    @Test
    fun closeCommitsQueuedRowsAndLaterRowsAreRefusedAndReported() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        repeat(3) { writer.offer(eventRow(tsMs = it.toLong())) }
        writer.drops.test {
            writer.close()
            assertEquals(3, committer.committedRows.size)

            assertFalse(writer.offer(eventRow(tsMs = 9)))
            assertEquals(DroppedInterval(Priority.EVENT, 9, 9, 1), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(1L, writer.stats.lostOnClose)
        assertEquals(0, writer.queued)

        writer.close() // a second close does nothing
        assertEquals(1, committer.batches.size)
    }

    @Test
    fun closeWaitsForTheBatchInFlightAndWritesItOnce() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        val gate = CompletableDeferred<Unit>()
        committer.gate = gate
        writer.offer(eventRow(tsMs = 1))
        writer.offer(eventRow(tsMs = 2))
        runCurrent()
        assertEquals(1, committer.attempts)

        val closing = launch { writer.close() }
        runCurrent()
        assertFalse(closing.isCompleted, "close waits for the batch in flight")

        committer.gate = null
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(closing.isCompleted)
        assertEquals(listOf(1L, 2L), committer.committedRows.map { it.tsMs })
        assertEquals(1, committer.attempts)
    }

    @Test
    fun aFailedCloseReportsTheUnwrittenRowsAndThrows() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        committer.failure = { IOException("disk I/O error") }
        writer.offer(eventRow(tsMs = 1))
        writer.offer(eventRow(tsMs = 4))
        writer.drops.test {
            assertFailsWith<IOException> { writer.close() }
            assertEquals(DroppedInterval(Priority.EVENT, 1, 4, 2), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(2L, writer.stats.lostOnClose)
        assertEquals(0, writer.queued)
    }

    @Test
    fun aCancelledScopeRefusesNewRowsAndCloseStillCommitsQueuedRows() = runTest {
        val committer = newCommitter()
        val parent = backgroundScope.coroutineContext[Job]
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(parent))
        val writer = newWriter(committer, scope = scope)
        writer.offer(eventRow(tsMs = 1))
        writer.offer(eventRow(tsMs = 2))

        // The scope ends before the loop runs, so the rows are still queued.
        scope.cancel()
        runCurrent()
        assertFalse(writer.offer(eventRow(tsMs = 3)))
        assertEquals(1L, writer.stats.lostOnClose)

        writer.close()
        assertEquals(listOf(1L, 2L), committer.committedRows.map { it.tsMs })
    }

    @Test
    fun closeIsBoundedWhenTheDatabaseHangsAndCountsTheRowsAsLost() = runTest {
        val committer = newCommitter()
        val writer = newWriter(committer)
        committer.gate = CompletableDeferred() // the database never answers
        writer.offer(eventRow(tsMs = 1))
        writer.offer(eventRow(tsMs = 2))
        runCurrent()
        // The first batch is in flight and hangs.
        writer.offer(eventRow(tsMs = 3)) // queued behind it

        val closeStartMs = testScheduler.currentTime
        assertFailsWith<CommitTimeoutException> { writer.close() }
        val bound = StoreBatchingWriter.CLOSE_TIMEOUT_MS + StoreBatchingWriter.COMMIT_TIMEOUT_MS
        assertTrue(testScheduler.currentTime - closeStartMs <= bound, "close does not wait forever")
        assertEquals(0, writer.queued)

        writer.drops.test {
            assertEquals(DroppedInterval(Priority.EVENT, 3, 3, 1), awaitItem())
            // The first batch goes in doubt after both limits and is counted then.
            assertEquals(DroppedInterval(Priority.EVENT, 1, 2, 2), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(3L, writer.stats.lostOnClose)
        assertTrue(committer.committedRows.isEmpty())
    }

    // Construction

    @Test
    fun invalidLimitsAreRefused() = runTest {
        val committer = newCommitter()
        assertFailsWith<IllegalArgumentException> { newWriter(committer, capacity = 0) }
        assertFailsWith<IllegalArgumentException> { newWriter(committer, batchRows = 0) }
        assertFailsWith<IllegalArgumentException> {
            StoreBatchingWriter(committer, health, backgroundScope, commitTimeoutMs = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            StoreBatchingWriter(committer, health, backgroundScope, commitTimeoutMs = 10_000, closeTimeoutMs = 9_999)
        }
        assertFailsWith<IllegalArgumentException> {
            StoreBatchingWriter(committer, health, backgroundScope, commitTimeoutMs = 10_000, stuckTimeoutMs = 9_999)
        }
    }

    @Test
    fun constraintFailuresAreRecognisedThroughTheirCauses() {
        assertTrue(StoreBatchingWriter.isConstraintFailure(FakeConstraintException()))
        assertTrue(StoreBatchingWriter.isConstraintFailure(IOException("wrapped", FakeConstraintException())))
        assertTrue(StoreBatchingWriter.isConstraintFailure(Exception("UNIQUE constraint failed: events.seq")))
        assertFalse(StoreBatchingWriter.isConstraintFailure(IOException("disk I/O error")))
    }
}
