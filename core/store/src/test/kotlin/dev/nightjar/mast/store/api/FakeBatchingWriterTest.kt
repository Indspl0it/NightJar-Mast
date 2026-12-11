package dev.nightjar.mast.store.api

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.fake.FakeBatchingWriter
import dev.nightjar.mast.store.api.fake.FakeDatabase
import dev.nightjar.mast.store.api.fake.FakeEventDao
import dev.nightjar.mast.store.api.fake.FakeLocationDao
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FakeBatchingWriterTest {
    private val db = FakeDatabase()
    private val events = FakeEventDao(db)
    private val locations = FakeLocationDao(db)

    @Test
    fun commitsInOneBatchWhenTheBatchIsFull() = runTest {
        val writer = FakeBatchingWriter(db, batchRows = 3)
        writer.offer(QueuedRow.Event(event(1, 10)))
        writer.offer(QueuedRow.Event(event(2, 20)))
        assertThat(writer.queued).isEqualTo(2)
        assertThat(writer.commitCount).isEqualTo(0)
        assertThat(events.eventsBetween(0, 100)).isEmpty()
        writer.offer(QueuedRow.Event(event(3, 30)))
        assertThat(writer.queued).isEqualTo(0)
        assertThat(writer.commitCount).isEqualTo(1)
        assertThat(events.eventsBetween(0, 100)).hasSize(3)
    }

    @Test
    fun groupCommitTakesEveryRowQueuedBeforeTheTaskRuns() = runTest {
        val writer = FakeBatchingWriter(db, scope = backgroundScope)
        writer.offer(QueuedRow.Location(fix(10)))
        writer.offer(QueuedRow.Location(fix(20)))
        assertThat(writer.queued).isEqualTo(2)
        runCurrent()
        assertThat(writer.queued).isEqualTo(0)
        assertThat(writer.commitCount).isEqualTo(1)
        assertThat(locations.latestFix()?.tsMs).isEqualTo(20)
        advanceTimeBy(24L * 60 * 60_000)
        assertThat(writer.commitCount).isEqualTo(1)
    }

    @Test
    fun flushCommitsEverythingQueued() = runTest {
        val writer = FakeBatchingWriter(db)
        writer.offer(QueuedRow.Event(event(1, 10)))
        writer.offer(QueuedRow.Location(fix(20)))
        writer.flush()
        assertThat(writer.queued).isEqualTo(0)
        assertThat(events.eventsBetween(0, 100)).hasSize(1)
        assertThat(locations.fixes(0, 100)).hasSize(1)
        writer.flush()
        assertThat(writer.commitCount).isEqualTo(1)
    }

    @Test
    fun overflowDropsTheLowestPriorityFirst() = runTest {
        val simId = events.upsertSim(sim())
        val writer = FakeBatchingWriter(db, capacity = 2)
        writer.holdCommits = true
        writer.drops.test {
            assertThat(writer.offer(QueuedRow.Event(event(1, 10)))).isTrue()
            assertThat(writer.offer(QueuedRow.Location(fix(20)))).isTrue()

            // Lower than every queued row: the incoming row is dropped.
            assertThat(writer.offer(QueuedRow.Sample(sample(30, simId)))).isFalse()
            assertThat(awaitItem()).isEqualTo(DroppedInterval(BatchingWriter.Priority.SAMPLE, 30, 30, 1))
            assertThat(writer.offer(QueuedRow.Neighbours(neighbours(40, simId)))).isFalse()
            assertThat(awaitItem().priority).isEqualTo(BatchingWriter.Priority.NEIGHBOUR)

            // Higher than the lowest queued row: the oldest row of the lowest priority is dropped.
            assertThat(writer.offer(QueuedRow.Event(event(2, 50)))).isTrue()
            assertThat(awaitItem()).isEqualTo(DroppedInterval(BatchingWriter.Priority.LOCATION, 20, 20, 1))
        }
        assertThat(writer.queued).isEqualTo(2)
        assertThat(writer.droppedIntervals.map { it.priority }).containsExactly(
            BatchingWriter.Priority.SAMPLE,
            BatchingWriter.Priority.NEIGHBOUR,
            BatchingWriter.Priority.LOCATION,
        ).inOrder()
        writer.flush()
        assertThat(events.eventsBetween(0, 100).map { it.seq }).containsExactly(1L, 2L).inOrder()
        assertThat(locations.latestFix()).isNull()
    }

    @Test
    fun heldCommitsWaitForFlush() = runTest {
        val writer = FakeBatchingWriter(db, batchRows = 1)
        writer.holdCommits = true
        writer.offer(QueuedRow.Event(event(1, 10)))
        assertThat(writer.queued).isEqualTo(1)
        writer.flush()
        assertThat(writer.queued).isEqualTo(0)
        assertThat(events.event(1)?.seq).isEqualTo(1)
    }
}
