package dev.nightjar.mast.recorder.replay.runner

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeClock
import dev.nightjar.mast.recorder.replay.source.RecordedBoot
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import kotlinx.coroutines.test.runTest
import okio.ByteString.Companion.encodeUtf8
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertFailsWith

/** Segmented replay runs: progress, cancel, resume after process death, failure and isolation. */
class ReplayRunnerTest {
    // Three boots in one day: a reboot at hour 10 and one at hour 20.
    private val boots = listOf(
        RecordedBoot("boot-c", T0 + 20 * HOUR_MS),
        RecordedBoot("boot-a", T0),
        RecordedBoot("boot-b", T0 + 10 * HOUR_MS),
    )
    private val day = ReplayRange(T0, T0 + 24 * HOUR_MS)
    private val clock = FakeClock(startWallMs = T0 + 48 * HOUR_MS)
    private val store = FakeRunStore()
    private val pipeline = HourlyPipeline()
    private val reader = BootReader(boots)

    private fun runner() = ReplayRunner(store, pipeline, reader, clock)

    @Test
    fun `a run replays one segment per boot and saves each with its findings`() = runTest {
        val runner = runner()
        val id = runner.start(ReplayRequest(day))
        assertThat(store.get(id)?.state).isEqualTo(ReplayRunState.QUEUED)

        val progress = ArrayList<ReplayProgress>()
        assertThat(runner.run(id) { progress += it }).isEqualTo(ReplayOutcome.COMPLETE)

        assertThat(pipeline.calls).containsExactly(
            ReplayRange(T0, T0 + 10 * HOUR_MS),
            ReplayRange(T0 + 10 * HOUR_MS, T0 + 20 * HOUR_MS),
            ReplayRange(T0 + 20 * HOUR_MS, T0 + 24 * HOUR_MS),
        ).inOrder()
        assertThat(progress.map { it.segmentsDone }).containsExactly(0, 1, 2, 3).inOrder()
        assertThat(progress.last().percent).isEqualTo(100)
        assertThat(progress.last().eventsReplayed).isEqualTo(24 * 9L)

        val record = store.get(id)!!
        assertThat(record.state).isEqualTo(ReplayRunState.COMPLETE)
        assertThat(record.finishedMs).isEqualTo(clock.wallMs())
        assertThat(store.findings[id]).hasSize(24)
        assertThat(record.summary).contains("\"segments_done\":3,\"segments_total\":3")
        assertThat(record.summary).contains("\"findings\":24")
        assertThat(store.writes).containsExactly(
            ReplayRunState.RUNNING,
            ReplayRunState.RUNNING,
            ReplayRunState.RUNNING,
            ReplayRunState.COMPLETE,
        ).inOrder()
    }

    @Test
    fun `a run stopped by process death continues from its saved segment with the same results`() = runTest {
        val whole = FakeRunStore()
        val wholeId = ReplayRunner(whole, HourlyPipeline(), reader, clock).let { r ->
            r.start(ReplayRequest(day)).also { r.run(it) }
        }

        var killed = false
        pipeline.hook = { range ->
            if (!killed && range.fromMs == T0 + 10 * HOUR_MS) {
                killed = true
                throw CancellationException("The system stopped the job.")
            }
        }
        val id = runner().start(ReplayRequest(day))
        assertFailsWith<CancellationException> { runner().run(id) }
        val saved = store.get(id)!!
        assertThat(saved.state).isEqualTo(ReplayRunState.RUNNING)
        assertThat(ReplayCheckpoint.decode(saved.checkpoint!!)!!.nextSegment).isEqualTo(1)
        assertThat(store.findings[id]).hasSize(10)

        // A new process: a new runner with the same store.
        assertThat(runner().run(id)).isEqualTo(ReplayOutcome.COMPLETE)
        assertThat(store.findings[id]).isEqualTo(whole.findings[wholeId])
        assertThat(store.get(id)!!.summary).isEqualTo(whole.get(wholeId)!!.summary)
        // The boots are read once: a resumed run keeps the segment limits of the first start.
        assertThat(reader.bootCalls).isEqualTo(2)
    }

    @Test
    fun `a failing segment leaves the run unfinished with its saved segments and asks for a restart`() = runTest {
        pipeline.hook = { range -> if (range.fromMs == T0 + 20 * HOUR_MS) throw IOException("disk read failed") }
        val runner = runner()
        val id = runner.start(ReplayRequest(day))

        assertThat(runner.run(id)).isEqualTo(ReplayOutcome.RETRY)

        assertThat(store.get(id)!!.state).isEqualTo(ReplayRunState.RUNNING)
        assertThat(store.findings[id]).hasSize(20)
        // The saved segments ran once each, and the failing one ran once. No timer runs it again.
        assertThat(pipeline.calls.count { it.fromMs == T0 }).isEqualTo(1)
        assertThat(pipeline.calls.count { it.fromMs == T0 + 20 * HOUR_MS }).isEqualTo(1)

        // The next start of the run continues from the saved segments.
        pipeline.hook = {}
        assertThat(runner.run(id)).isEqualTo(ReplayOutcome.COMPLETE)
        assertThat(pipeline.calls.count { it.fromMs == T0 }).isEqualTo(1)
    }

    @Test
    fun `a failing store write also asks for a retry`() = runTest {
        store.failCommit = IOException("database is locked")
        val runner = runner()
        val id = runner.start(ReplayRequest(day))
        assertThat(runner.run(id)).isEqualTo(ReplayOutcome.RETRY)
        assertThat(store.findings[id]).isNull()

        store.failCommit = null
        assertThat(runner.run(id)).isEqualTo(ReplayOutcome.COMPLETE)
        assertThat(store.findings[id]).hasSize(24)
    }

    @Test
    fun `a cancel during a segment wins and the segment is not saved`() = runTest {
        val runner = runner()
        val id = runner.start(ReplayRequest(day))
        pipeline.hook = { range ->
            if (range.fromMs == T0 + 10 * HOUR_MS) assertThat(runner.cancel(id)).isEqualTo(ReplayCancel.CANCELLED)
        }

        assertThat(runner.run(id)).isEqualTo(ReplayOutcome.CANCELLED)
        assertThat(store.get(id)!!.state).isEqualTo(ReplayRunState.CANCELLED)
        assertThat(store.findings[id]).hasSize(10)

        // A cancelled run never runs again.
        pipeline.calls.clear()
        assertThat(runner.run(id)).isEqualTo(ReplayOutcome.CANCELLED)
        assertThat(pipeline.calls).isEmpty()
    }

    @Test
    fun `cancel gives the precise result for queued, finished and missing runs`() = runTest {
        val runner = runner()
        val queued = runner.start(ReplayRequest(day))
        assertThat(runner.cancel(queued)).isEqualTo(ReplayCancel.CANCELLED)
        assertThat(store.get(queued)!!.finishedMs).isEqualTo(clock.wallMs())
        assertThat(runner.cancel(queued)).isEqualTo(ReplayCancel.ALREADY_FINISHED)

        val done = runner.start(ReplayRequest(day))
        runner.run(done)
        assertThat(runner.cancel(done)).isEqualTo(ReplayCancel.ALREADY_FINISHED)
        assertThat(store.get(done)!!.state).isEqualTo(ReplayRunState.COMPLETE)

        assertThat(runner.cancel(999)).isEqualTo(ReplayCancel.MISSING)
    }

    @Test
    fun `cancel reads again when a segment commit changes the row between its read and its write`() = runTest {
        val runner = runner()
        val id = runner.start(ReplayRequest(day))
        var raced = false
        store.beforeWrite = {
            if (!raced) {
                raced = true
                // A segment commit moves the row to running before the cancel writes.
                store.put(store.get(id)!!.copy(state = ReplayRunState.RUNNING))
            }
        }
        assertThat(runner.cancel(id)).isEqualTo(ReplayCancel.CANCELLED)
        assertThat(store.get(id)!!.state).isEqualTo(ReplayRunState.CANCELLED)
    }

    @Test
    fun `a run that completes during a cancel stays complete`() = runTest {
        val runner = runner()
        val id = runner.start(ReplayRequest(day))
        var raced = false
        store.beforeWrite = {
            if (!raced) {
                raced = true
                store.put(store.get(id)!!.copy(state = ReplayRunState.COMPLETE))
            }
        }
        assertThat(runner.cancel(id)).isEqualTo(ReplayCancel.ALREADY_FINISHED)
        assertThat(store.get(id)!!.state).isEqualTo(ReplayRunState.COMPLETE)
    }

    @Test
    fun `a missing or deleted run ends as missing`() = runTest {
        val runner = runner()
        assertThat(runner.run(42)).isEqualTo(ReplayOutcome.MISSING)

        val id = runner.start(ReplayRequest(day))
        pipeline.hook = { store.delete(id) }
        assertThat(runner.run(id)).isEqualTo(ReplayOutcome.MISSING)
        assertThat(store.findings[id]).isNull()
    }

    @Test
    fun `a checkpoint that cannot be read fails the run`() = runTest {
        val runner = runner()
        val id = runner.start(ReplayRequest(day))
        store.put(store.get(id)!!.copy(checkpoint = "not a checkpoint".encodeUtf8()))
        assertThat(runner.run(id)).isEqualTo(ReplayOutcome.FAILED)
        assertThat(store.get(id)!!.state).isEqualTo(ReplayRunState.FAILED)
        assertThat(store.get(id)!!.summary).contains("cannot be read")
        assertThat(pipeline.calls).isEmpty()

        val noCheckpoint = runner.start(ReplayRequest(day))
        store.put(store.get(noCheckpoint)!!.copy(checkpoint = null))
        assertThat(runner.run(noCheckpoint)).isEqualTo(ReplayOutcome.FAILED)
    }

    @Test
    fun `the end of the range is cut to now and the request is saved for display`() = runTest {
        val runner = runner()
        val future = ReplayRange(T0 + 40 * HOUR_MS, T0 + 100 * HOUR_MS, sims = setOf(1, 0))
        val id = runner.start(ReplayRequest(future, listOf(ReplayAnalyzer("null_cipher", 2))))
        val record = store.get(id)!!
        val checkpoint = ReplayCheckpoint.decode(record.checkpoint!!)!!
        assertThat(checkpoint.range).isEqualTo(ReplayRange(T0 + 40 * HOUR_MS, clock.wallMs(), setOf(0, 1)))
        assertThat(record.sourceRef).isEqualTo("${T0 + 40 * HOUR_MS}-${clock.wallMs()};sims=0,1")
        assertThat(record.analyzers).isEqualTo("[{\"id\":\"null_cipher\",\"version\":2,\"origin\":\"archive\"}]")

        // A range wholly in the future becomes empty at now: one empty segment, no pipeline call.
        val later = runner.start(ReplayRequest(ReplayRange(T0 + 60 * HOUR_MS, T0 + 70 * HOUR_MS)))
        assertThat(runner.run(later)).isEqualTo(ReplayOutcome.COMPLETE)
        assertThat(store.findings[later]).isEmpty()
    }

    @Test
    fun `the pipeline gets the chosen analyzers and the SIM selection of the run`() = runTest {
        val seen = ArrayList<List<ReplayAnalyzer>>()
        val recording = ReplayPipeline { range, analyzers ->
            seen += analyzers
            pipeline.replay(range, analyzers)
        }
        val runner = ReplayRunner(store, recording, reader, clock)
        val analyzers = listOf(ReplayAnalyzer("null_cipher"), ReplayAnalyzer("network_downgrade", 3))
        val id = runner.start(ReplayRequest(day.copy(sims = setOf(1)), analyzers))
        runner.run(id)
        assertThat(seen).containsExactly(analyzers, analyzers, analyzers)
        assertThat(pipeline.calls.map { it.sims }.toSet()).containsExactly(setOf(1))
    }

    @Test
    fun `replay results go only to the run store`() = runTest {
        // The runner has no other output: the store is its only write port. Every finding it saved
        // belongs to the replay run, and the run row is the only row it changed.
        val runner = runner()
        val id = runner.start(ReplayRequest(day))
        runner.run(id)
        assertThat(store.findings.keys).containsExactly(id)
        assertThat(store.unfinished()).isEmpty()
        assertThat(runner.unfinished()).isEmpty()
    }

    @Test
    fun `unfinished lists queued and running runs, oldest first`() = runTest {
        val runner = runner()
        val a = runner.start(ReplayRequest(day))
        clock.advanceMs(1)
        val b = runner.start(ReplayRequest(day))
        clock.advanceMs(1)
        val c = runner.start(ReplayRequest(day))
        runner.cancel(b)
        assertThat(runner.unfinished()).containsExactly(a, c).inOrder()
    }
}
