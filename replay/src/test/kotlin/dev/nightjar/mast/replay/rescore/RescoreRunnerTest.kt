package dev.nightjar.mast.replay.rescore

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.store.FakeIncidentStore
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.replay.engine.ReplayEngine
import dev.nightjar.mast.replay.engine.ReplaySource
import dev.nightjar.mast.replay.engine.appParts
import dev.nightjar.mast.replay.engine.eventsOf
import dev.nightjar.mast.replay.report.ReportFixtures
import dev.nightjar.mast.replay.report.ReportFixtures.MINUTE_NS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** The recovery runner, with the real engine and the installed rules, and the in-memory incident store. */
class RescoreRunnerTest {
    private val store = FakeIncidentStore()
    private val logged = ArrayList<Pair<IncidentId, RescoredBy>>()
    private val ranges = ArrayList<Pair<Long, Long>>()

    private fun runner(source: ReplaySource = eventsOf(), dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined) =
        RescoreRunner(
            newRescorer = { Rescorer(ReplayEngine(appParts()), store, { id, by -> logged += id to by }, nowMs = { NOW }) },
            sourceFor = { from, to ->
                ranges += from to to
                source
            },
            dispatcher = dispatcher,
        )

    private fun incident(id: Long, minute: Long, open: Boolean = false): Incident =
        ReportFixtures.incident(
            id,
            startNs = minute * MINUTE_NS,
            verdict = Verdict.WORTH_A_LOOK,
            sims = setOf(SimSlot(0)),
            type = IncidentType.SIM_ID_REQUESTED,
        ).copy(open = open)

    @Test
    fun `a range is replayed through the engine and the result is written at once`() = runTest {
        store.upsert(incident(1, minute = 0))

        val result = runner().run(0L, Long.MAX_VALUE / 2)

        assertThat(result!!.updated).containsExactly(IncidentId(1))
        assertThat(store.get(IncidentId(1))!!.verdict).isEqualTo(Verdict.INFO)
        assertThat(logged.map { it.first }).containsExactly(IncidentId(1))
        assertThat(ranges).containsExactly(0L to Long.MAX_VALUE / 2)
    }

    @Test
    fun `an open incident of the range is left as it is`() = runTest {
        store.upsert(incident(2, minute = 0, open = true))

        val result = runner().run(0L, Long.MAX_VALUE / 2)

        assertThat(result!!.conflicts).containsExactly(IncidentId(2))
        assertThat(store.get(IncidentId(2))!!.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun `a range that is not valid is ignored and nothing is built`() = runTest {
        store.upsert(incident(3, minute = 0))
        val built = AtomicInteger()
        val runner = RescoreRunner(
            newRescorer = { built.incrementAndGet(); error("must not be built") },
            sourceFor = { _, _ -> eventsOf() },
            dispatcher = Dispatchers.Unconfined,
        )

        assertThat(runner.run(-1L, 10L)).isNull()
        assertThat(runner.run(20L, 10L)).isNull()

        assertThat(built.get()).isEqualTo(0)
        assertThat(store.get(IncidentId(3))!!.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun `a failure is thrown before anything is written`() = runTest {
        store.upsert(incident(4, minute = 0))
        val broken = ReplaySource { kotlinx.coroutines.flow.flow { throw dev.nightjar.mast.replay.engine.ReplayException("unreadable") } }

        var thrown: Throwable? = null
        try {
            runner(broken).run(0L, 10L)
        } catch (e: dev.nightjar.mast.replay.engine.ReplayException) {
            thrown = e
        }

        assertThat(thrown).isNotNull()
        assertThat(store.get(IncidentId(4))!!.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(logged).isEmpty()
    }

    @Test
    fun `two re-scores never run at the same time`() = runBlocking {
        val running = AtomicInteger()
        val highest = AtomicInteger()
        val runner = RescoreRunner(
            newRescorer = {
                highest.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                Thread.sleep(100L)
                running.decrementAndGet()
                error("stop after the overlap check")
            },
            sourceFor = { _, _ -> eventsOf() },
            dispatcher = Dispatchers.Default,
        )

        val first = async { runCatching { runner.run(0L, 10L) } }
        val second = async { runCatching { runner.run(0L, 10L) } }
        first.await()
        second.await()

        assertThat(highest.get()).isEqualTo(1)
    }

    private companion object {
        const val NOW: Long = 1_795_100_000_000L
    }
}
