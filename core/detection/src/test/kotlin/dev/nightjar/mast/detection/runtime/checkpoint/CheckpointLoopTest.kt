package dev.nightjar.mast.detection.runtime.checkpoint

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.detection.runtime.exec.AnalyzerState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CheckpointLoopTest {

    private val clocks = TestClocks()
    private val store = InMemoryCheckpointStore()
    private val checkpointer = AnalyzerCheckpointer(store, mapOf("cloned_cell" to 2), clocks.elapsed, clocks.wall)

    private var snapshots = 0
    private val source = LaneSnapshotSource {
        snapshots++
        listOf(
            LaneSnapshot(
                0,
                mapOf("cloned_cell" to AnalyzerState.Kotlin(byteArrayOf(snapshots.toByte()), emptyList())),
                setOf("cloned_cell"),
                null,
            ),
        )
    }

    /** A source whose lanes report each change through [changed]. */
    private inner class ChangingSource : LaneSnapshotSource {
        val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

        override val changes: Flow<Unit> = changed

        override suspend fun snapshot(): Collection<LaneSnapshot> = source.snapshot()
    }

    @Test
    fun `it saves when a change comes and never by timer`() = runTest {
        val changing = ChangingSource()
        val job = launch { CheckpointLoop(checkpointer, changing).run() }
        runCurrent()

        // No change, no save, however long it takes.
        advanceTimeBy(3_600_000)
        runCurrent()
        assertThat(store.writes).isEmpty()

        // A change saves at once, with no wait.
        changing.changed.emit(Unit)
        runCurrent()
        assertThat(store.writes).hasSize(1)

        // No change after that: no further save, however long it takes.
        advanceTimeBy(3_600_000)
        runCurrent()
        assertThat(store.writes).hasSize(1)
        job.cancel()
    }

    @Test
    fun `it saves once more when it stops`() = runTest {
        val job = launch { CheckpointLoop(checkpointer, source).run() }
        advanceTimeBy(10_000)
        runCurrent()
        job.cancel()
        job.join()
        assertThat(store.writes).hasSize(1)
        assertThat(store.rows.getValue("cloned_cell" to 0).let { CheckpointCodec.decode(it.state)?.state })
            .isEqualTo(AnalyzerState.Kotlin(byteArrayOf(1), emptyList()))
    }

    @Test
    fun `a snapshot that throws is skipped and the loop goes on`() = runTest {
        var calls = 0
        val flaky = LaneSnapshotSource {
            calls++
            if (calls == 1) error("lane busy")
            emptyList()
        }
        val loop = CheckpointLoop(checkpointer, flaky)
        assertThat(loop.saveOnce()).isNull()
        assertThat(loop.saveOnce()).isNotNull()
    }

    @Test
    fun `a stuck store cannot hold the stop for longer than the timeout`() = runTest {
        val stuck = object : CheckpointStore {
            override suspend fun write(records: List<CheckpointRecord>) {
                awaitCancellation()
            }

            override suspend fun read(simIndex: Int): List<CheckpointRecord> = emptyList()
            override suspend fun delete(analyzerId: String, simIndex: Int) = Unit
        }
        val loop = CheckpointLoop(
            AnalyzerCheckpointer(stuck, mapOf("cloned_cell" to 2), clocks.elapsed, clocks.wall),
            source,
            stopSaveTimeoutMs = 500,
        )
        val job = launch { loop.run() }
        runCurrent()
        val stoppedAt = currentTime
        job.cancel()
        job.join()
        assertThat(currentTime - stoppedAt).isAtMost(500)
    }

    @Test
    fun `the stop timeout must be positive`() {
        assertThat(runCatching { CheckpointLoop(checkpointer, source, stopSaveTimeoutMs = 0) }.isFailure).isTrue()
    }
}
