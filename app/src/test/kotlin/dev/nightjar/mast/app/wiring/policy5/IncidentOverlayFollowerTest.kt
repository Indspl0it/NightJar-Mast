package dev.nightjar.mast.app.wiring.policy5

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.triggers.incident.IncidentOverlays
import dev.nightjar.mast.policy.triggers.incident.ReactionContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IncidentOverlayFollowerTest {
    private val sim = SimSlot(0)
    private val now = 1_700_000_000_000L
    private val lockdown = ReactionContext(mapOf(sim to Level.LOCKDOWN), radioOffOptedIn = true, nowMs = now)

    private fun incident(id: Long) = Incident(
        id = IncidentId(id),
        type = IncidentType.UNTRUSTED_TOWER,
        verdict = Verdict.LIKELY_ATTACK,
        verdictBeforeGates = Verdict.LIKELY_ATTACK,
        sims = setOf(sim),
        cells = emptyList(),
        startNs = 0L,
        endNs = 1_000L,
        startEpochMs = now - 5_000L,
        endEpochMs = now - 1_000L,
        open = true,
        foldCount = 1,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    @Test
    fun `with no overlay it merges nothing and does not spin`() = runTest {
        var refreshes = 0
        val job = IncidentOverlayFollower(IncidentOverlays()) { refreshes++ }.start(backgroundScope)
        runCurrent()
        advanceTimeBy(24L * 60L * 60L * 1_000L)
        runCurrent()

        assertThat(refreshes).isEqualTo(0)
        assertThat(job.isActive).isTrue()
    }

    @Test
    fun `an overlay that starts and an overlay that ends each merge the desired state`() = runTest {
        var refreshes = 0
        val overlays = IncidentOverlays()
        IncidentOverlayFollower(overlays) { refreshes++ }.start(backgroundScope)
        runCurrent()

        overlays.onIncident(incident(1), lockdown)
        runCurrent()
        assertThat(refreshes).isEqualTo(1)

        overlays.onIncidentClosed(IncidentId(1), now + 1_000L)
        runCurrent()
        assertThat(refreshes).isEqualTo(2)
    }

    @Test
    fun `a merge that fails does not stop the next merge`() = runTest {
        var calls = 0
        val overlays = IncidentOverlays()
        IncidentOverlayFollower(overlays) {
            calls++
            if (calls == 1) throw IllegalStateException("synthetic merge failure")
        }.start(backgroundScope)
        runCurrent()

        overlays.onIncident(incident(1), lockdown)
        runCurrent()
        overlays.onIncident(incident(2), lockdown)
        runCurrent()

        assertThat(calls).isEqualTo(2)
    }
}
