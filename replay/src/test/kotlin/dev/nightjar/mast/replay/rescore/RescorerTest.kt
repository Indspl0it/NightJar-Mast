package dev.nightjar.mast.replay.rescore

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.store.FakeIncidentStore
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.replay.engine.AnalyzerPin
import dev.nightjar.mast.replay.engine.AnalyzerRun
import dev.nightjar.mast.replay.engine.FORCING_REJECT
import dev.nightjar.mast.replay.engine.FORCING_REJECT_VERSION
import dev.nightjar.mast.replay.engine.ReplayEngine
import dev.nightjar.mast.replay.engine.appParts
import dev.nightjar.mast.replay.engine.eventsOf
import dev.nightjar.mast.replay.report.ReportFixtures
import dev.nightjar.mast.replay.report.ReportFixtures.MINUTE_NS
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException

class RescorerTest {
    private val store = FakeIncidentStore()
    private val logged = ArrayList<Pair<IncidentId, RescoredBy>>()
    private val log = RescoreLog { id, by -> logged += id to by }
    private val rescorer = Rescorer(ReplayEngine(appParts()), store, log, nowMs = { NOW })
    private val request = RescoreRequest(0, Long.MAX_VALUE / 2)

    private fun incident(
        id: Long,
        minute: Long,
        verdict: Verdict = Verdict.WORTH_A_LOOK,
        sim: Int = 0,
        type: IncidentType = IncidentType.SIM_ID_REQUESTED,
        open: Boolean = false,
    ): Incident = ReportFixtures.incident(id, startNs = minute * MINUTE_NS, verdict = verdict, sims = setOf(SimSlot(sim)), type = type)
        .copy(open = open)

    private fun replayed(vararg incidents: Incident) = ReportFixtures.result(
        ReportFixtures.plain(*incidents),
        analyzers = listOf(AnalyzerRun("imsi_catcher", 2, "archive", 3L)),
    )

    private suspend fun stored(vararg incidents: Incident): List<Incident> = incidents.map { store.upsert(it); it }

    // --- Planning ----------------------------------------------------------------------------------

    @Test
    fun `the plan lists added, removed and verdict changed incidents and changes nothing`() = runTest {
        val kept = incident(1, minute = 0)
        val raised = incident(2, minute = 100, verdict = Verdict.INFO)
        val gone = incident(3, minute = 200, sim = 1)
        val live = stored(kept, raised, gone)

        val plan = rescorer.plan(
            request,
            live,
            liveComplete = true,
            replayed(
                incident(0, minute = 0),
                incident(0, minute = 100, verdict = Verdict.LIKELY_ATTACK),
                incident(0, minute = 300, type = IncidentType.FORCED_2G),
            ),
        )

        assertThat(plan.removed).containsExactly(gone)
        assertThat(plan.added.map { it.type }).containsExactly(IncidentType.FORCED_2G)
        assertThat(plan.changed.map { it.live }).containsExactly(raised)
        assertThat(plan.changed.single().replayed.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(plan.changed.single().changes).contains("verdict")
        assertThat(plan.sameVerdict).isEqualTo(1)
        assertThat(plan.empty).isFalse()
        assertThat(store.all).containsExactlyElementsIn(live)
        assertThat(logged).isEmpty()
    }

    @Test
    fun `incidents match by wall-clock time, not by the replay event clock`() = runTest {
        val live = incident(1, minute = 10)
        // The replay clock runs on after a boot, so the event time differs; the wall-clock time is the same.
        val replay = live.copy(id = IncidentId(0), startNs = live.startNs + 1_000 * MINUTE_NS, endNs = live.endNs + 1_000 * MINUTE_NS)

        val plan = rescorer.plan(request, stored(live), liveComplete = true, replayed(replay))

        assertThat(plan.empty).isTrue()
        assertThat(plan.sameVerdict).isEqualTo(1)
    }

    @Test
    fun `replayed incidents outside the range and SIMs outside the request are left out`() = runTest {
        val start = ReportFixtures.WALL_MS
        val narrow = RescoreRequest(start, start + 60 * 60_000L, sims = setOf(0))
        val plan = rescorer.plan(
            narrow,
            emptyList(),
            liveComplete = true,
            replayed(incident(0, minute = 10), incident(0, minute = 20, sim = 1), incident(0, minute = 120)),
        )

        assertThat(plan.added.map { it.startNs }).containsExactly(10 * MINUTE_NS)
    }

    @Test
    fun `the plan says that baselines are never today's baseline`() = runTest {
        val plan = rescorer.plan(request, emptyList(), liveComplete = true, replayed())

        assertThat(plan.problems).contains(Rescorer.BASELINE_NOTE)
        assertThat(plan.empty).isTrue()
    }

    @Test
    fun `a range with too many live incidents is marked incomplete`() = runTest {
        val small = Rescorer(ReplayEngine(appParts()), store, log, maxLive = 1, nowMs = { NOW })
        stored(incident(1, minute = 0), incident(2, minute = 10))

        val plan = small.recompute(request, eventsOf())

        assertThat(plan.liveComplete).isFalse()
        assertThat(plan.removed).hasSize(1)
        assertThat(plan.problems.joinToString()).contains("more than 1 incidents")
    }

    // --- Accepting ---------------------------------------------------------------------------------

    @Test
    fun `accepting writes each change and records who re-scored it`() = runTest {
        val raised = incident(2, minute = 100, verdict = Verdict.INFO)
        val gone = incident(3, minute = 200)
        val live = stored(raised, gone)
        val plan = rescorer.plan(
            request,
            live,
            liveComplete = true,
            replayed(
                incident(0, minute = 100, verdict = Verdict.LIKELY_ATTACK).copy(gatesApplied = setOf(GateId.entries.first())),
                incident(0, minute = 300, type = IncidentType.FORCED_2G),
            ),
        )

        val result = rescorer.accept(plan)

        assertThat(result.updated).containsExactly(IncidentId(2), IncidentId(3))
        assertThat(result.added).hasSize(1)
        assertThat(result.conflicts).isEmpty()
        val raisedNow = store.get(IncidentId(2))!!
        assertThat(raisedNow.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(raisedNow.gatesApplied).containsExactly(GateId.entries.first())
        assertThat(store.get(IncidentId(3))!!.verdict).isEqualTo(Verdict.INFO)
        val addedNow = store.get(result.added.single())!!
        assertThat(addedNow.type).isEqualTo(IncidentType.FORCED_2G)
        assertThat(addedNow.open).isFalse()
        assertThat(logged.map { it.first }).containsExactly(IncidentId(2), IncidentId(3), result.added.single())
        assertThat(logged.map { it.second }.distinct()).containsExactly(RescoredBy(listOf("imsi_catcher@2"), NOW))
    }

    @Test
    fun `an incident that changed after the plan is a conflict and stays as it is`() = runTest {
        val raised = incident(2, minute = 100, verdict = Verdict.INFO)
        val plan = rescorer.plan(request, stored(raised), true, replayed(incident(0, minute = 100, verdict = Verdict.WORTH_A_LOOK)))
        store.setUserVerdict(IncidentId(2), UserVerdict.FALSE_ALARM)

        val result = rescorer.accept(plan)

        assertThat(result.conflicts).containsExactly(IncidentId(2))
        assertThat(result.updated).isEmpty()
        assertThat(store.get(IncidentId(2))!!.verdict).isEqualTo(Verdict.INFO)
        assertThat(logged).isEmpty()
    }

    @Test
    fun `an open incident is a conflict, because the live correlator still owns it`() = runTest {
        val open = incident(2, minute = 100, verdict = Verdict.INFO, open = true)
        val plan = rescorer.plan(request, stored(open), true, replayed(incident(0, minute = 100)))

        assertThat(rescorer.accept(plan).conflicts).containsExactly(IncidentId(2))
        assertThat(store.get(IncidentId(2))!!.verdict).isEqualTo(Verdict.INFO)
    }

    @Test
    fun `an incident that is gone is reported as missing`() = runTest {
        val gone = incident(9, minute = 100)
        // The plan saw an incident that the store no longer has.
        val plan = rescorer.plan(request, listOf(gone), true, replayed())

        val result = rescorer.accept(plan)

        assertThat(result.missing).containsExactly(IncidentId(9))
        assertThat(store.all).isEmpty()
    }

    @Test
    fun `a plan is accepted once, so added incidents are never stored twice`() = runTest {
        val plan = rescorer.plan(request, emptyList(), true, replayed(incident(0, minute = 5)))

        val first = rescorer.accept(plan)
        val second = rescorer.accept(plan)

        assertThat(first.added).hasSize(1)
        assertThat(second.alreadyAccepted).isTrue()
        assertThat(second.added).isEmpty()
        assertThat(store.all).hasSize(1)
    }

    @Test
    fun `a log that fails does not undo the change and is reported`() = runTest {
        val failing = Rescorer(ReplayEngine(appParts()), store, { _, _ -> throw IOException("disk full") }, nowMs = { NOW })
        val plan = failing.plan(request, emptyList(), true, replayed(incident(0, minute = 5)))

        val result = failing.accept(plan)

        assertThat(result.added).hasSize(1)
        assertThat(result.notLogged).containsExactlyElementsIn(result.added)
        assertThat(store.all).hasSize(1)
    }

    // --- Replay ------------------------------------------------------------------------------------

    @Test
    fun `a re-check with no stored events removes the live incidents only after accept`() = runTest {
        val live = stored(incident(1, minute = 0))

        val plan = rescorer.recompute(RescoreRequest(0, Long.MAX_VALUE / 2, listOf(AnalyzerPin(FORCING_REJECT, FORCING_REJECT_VERSION))), eventsOf())

        assertThat(plan.removed).containsExactlyElementsIn(live)
        assertThat(plan.analyzers.map { it.id }).containsExactly(FORCING_REJECT)
        assertThat(store.get(IncidentId(1))!!.verdict).isEqualTo(Verdict.WORTH_A_LOOK)

        rescorer.accept(plan)

        assertThat(store.get(IncidentId(1))!!.verdict).isEqualTo(Verdict.INFO)
        assertThat(logged.single().second.analyzers).containsExactly("$FORCING_REJECT@$FORCING_REJECT_VERSION")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a range that ends before it starts is refused`() {
        RescoreRequest(10, 5)
    }

    private companion object {
        const val NOW: Long = 1_795_100_000_000L
    }
}
