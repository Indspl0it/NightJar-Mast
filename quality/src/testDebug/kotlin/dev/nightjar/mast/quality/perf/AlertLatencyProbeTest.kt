package dev.nightjar.mast.quality.perf

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.service.control.Notifier
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RedirectObserved
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlertLatencyProbeTest {
    private var nowNs = 0L
    private val probe = AlertLatencyProbe { nowNs }

    @Test
    fun theLatencyIsFromTheLastTriggerOnTheSameSim() {
        probe.onEvent(redirect(sim = 0, tsNs = 1_000_000_000L))
        probe.onEvent(identity(sim = 0, tsNs = 2_000_000_000L))
        probe.onEvent(identity(sim = 1, tsNs = 2_500_000_000L))
        nowNs = 3_200_000_000L
        probe.onPost(alert(sim = 0))

        val sample = probe.snapshot().first.single()
        assertEquals(0, sample.sim)
        assertEquals(1_200L, sample.latencyMs)
        assertEquals(3_200L, sample.postedElapsedMs)
    }

    @Test
    fun noTriggerOrATriggerInTheFutureIsUnknown() {
        nowNs = 5_000_000_000L
        probe.onPost(alert(sim = 0))
        probe.onEvent(identity(sim = 1, tsNs = 9_000_000_000L))
        probe.onPost(alert(sim = 1))
        val (samples, _) = probe.snapshot()
        assertNull(samples[0].latencyMs)
        assertNull(samples[1].latencyMs)
    }

    @Test
    fun otherEventsBadTimesAndOlderTriggersAreIgnored() {
        probe.onEvent(NormalizedEvent(sim = 0, ts_elapsed_ns = 4_000_000_000L))
        probe.onEvent(identity(sim = 0, tsNs = 0L))
        probe.onEvent(identity(sim = -2, tsNs = 4_000_000_000L))
        probe.onEvent(identity(sim = 0, tsNs = 3_000_000_000L))
        probe.onEvent(identity(sim = 0, tsNs = 2_000_000_000L))
        nowNs = 3_500_000_000L
        probe.onPost(alert(sim = 0))
        assertEquals(500L, probe.snapshot().first.single().latencyMs)
    }

    @Test
    fun theSamplesAreBoundedAndResetClearsAll() {
        probe.onEvent(identity(sim = 0, tsNs = 1L))
        repeat(AlertLatencyProbe.MAX_SAMPLES + 5) { probe.onPost(alert(sim = 0)) }
        val (samples, dropped) = probe.snapshot()
        assertEquals(AlertLatencyProbe.MAX_SAMPLES, samples.size)
        assertEquals(5L, dropped)

        probe.reset()
        assertEquals(0, probe.snapshot().first.size)
        assertEquals(0L, probe.snapshot().second)
        probe.onPost(alert(sim = 0))
        assertNull("A reset must forget the trigger times.", probe.snapshot().first.single().latencyMs)
    }

    @Test
    fun theProbingNotifierAlwaysPostsAndPassesTheOtherCalls() = runTest {
        val calls = mutableListOf<String>()
        val delegate = object : Notifier {
            override suspend fun post(alert: AlertRequest) {
                calls += "post"
            }

            override suspend fun resolve(incidentId: IncidentId) {
                calls += "resolve"
            }

            override suspend fun cancel(incidentId: IncidentId) {
                calls += "cancel"
            }
        }
        val failing = AlertLatencyProbe { throw IllegalStateException("clock failed") }
        val notifier = ProbingNotifier(delegate, failing)
        notifier.post(alert(sim = 0))
        notifier.resolve(IncidentId(1L))
        notifier.cancel(IncidentId(1L))
        assertEquals(listOf("post", "resolve", "cancel"), calls)

        ProbingNotifier(delegate, probe).post(alert(sim = 0))
        assertEquals(1, probe.snapshot().first.size)
    }

    private fun identity(sim: Int, tsNs: Long) =
        NormalizedEvent(sim = sim, ts_elapsed_ns = tsNs, identity_requested = IdentityRequested())

    private fun redirect(sim: Int, tsNs: Long) =
        NormalizedEvent(sim = sim, ts_elapsed_ns = tsNs, redirect_observed = RedirectObserved())

    private fun alert(sim: Int) = AlertRequest(
        incidentId = IncidentId(1L),
        type = IncidentType.entries.first(),
        verdict = Verdict.entries.first(),
        sim = SimSlot(sim),
        openedMs = 0L,
    )
}
