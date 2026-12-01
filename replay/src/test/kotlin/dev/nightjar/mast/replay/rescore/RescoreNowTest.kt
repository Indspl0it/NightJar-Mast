package dev.nightjar.mast.replay.rescore

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.store.FakeIncidentStore
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.replay.engine.ReplayEngine
import dev.nightjar.mast.replay.engine.ReplayException
import dev.nightjar.mast.replay.engine.ReplaySource
import dev.nightjar.mast.replay.engine.appParts
import dev.nightjar.mast.replay.engine.eventsOf
import dev.nightjar.mast.replay.report.ReportFixtures
import dev.nightjar.mast.replay.report.ReportFixtures.MINUTE_NS
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The recovery entry: a real replay through the engine and the installed rules, then the write. */
class RescoreNowTest {
    private val store = FakeIncidentStore()
    private val logged = ArrayList<Pair<IncidentId, RescoredBy>>()
    private val rescorer = Rescorer(ReplayEngine(appParts()), store, { id, by -> logged += id to by }, nowMs = { NOW })
    private val request = RescoreRequest(0, Long.MAX_VALUE / 2)

    private fun incident(id: Long, minute: Long, open: Boolean = false): Incident =
        ReportFixtures.incident(
            id,
            startNs = minute * MINUTE_NS,
            verdict = Verdict.WORTH_A_LOOK,
            sims = setOf(SimSlot(0)),
            type = IncidentType.SIM_ID_REQUESTED,
        ).copy(open = open)

    @Test
    fun `stored events that give no incident settle a closed live incident to Info and log it`() = runTest {
        store.upsert(incident(1, minute = 0))

        val result = rescorer.rescoreNow(request, eventsOf())

        assertThat(result.updated).containsExactly(IncidentId(1))
        assertThat(store.get(IncidentId(1))!!.verdict).isEqualTo(Verdict.INFO)
        assertThat(logged.map { it.first }).containsExactly(IncidentId(1))
        assertThat(logged.single().second.atMs).isEqualTo(NOW)
    }

    @Test
    fun `an open incident is left as it is and reported as a conflict`() = runTest {
        store.upsert(incident(2, minute = 0, open = true))

        val result = rescorer.rescoreNow(request, eventsOf())

        assertThat(result.conflicts).containsExactly(IncidentId(2))
        assertThat(result.updated).isEmpty()
        assertThat(store.get(IncidentId(2))!!.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(logged).isEmpty()
    }

    @Test
    fun `a range with no live incident and no event changes nothing`() = runTest {
        val result = rescorer.rescoreNow(request, eventsOf())

        assertThat(result.updated).isEmpty()
        assertThat(result.added).isEmpty()
        assertThat(store.all).isEmpty()
        assertThat(logged).isEmpty()
    }

    @Test
    fun `a source that cannot be read throws before anything is written`() = runTest {
        store.upsert(incident(3, minute = 0))
        val broken = ReplaySource { flow { throw ReplayException("the stored events cannot be read") } }

        var thrown: Throwable? = null
        try {
            rescorer.rescoreNow(request, broken)
        } catch (e: ReplayException) {
            thrown = e
        }

        assertThat(thrown).isNotNull()
        assertThat(store.get(IncidentId(3))!!.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(logged).isEmpty()
    }

    private companion object {
        const val NOW: Long = 1_795_100_000_000L
    }
}
