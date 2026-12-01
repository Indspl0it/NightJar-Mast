package dev.nightjar.mast.policy.triggers.incident

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.OverlayEnd
import dev.nightjar.mast.policy.triggers.incident.IncidentFixtures.NOW
import dev.nightjar.mast.policy.triggers.incident.IncidentFixtures.SIM0
import dev.nightjar.mast.policy.triggers.incident.IncidentFixtures.SIM1
import dev.nightjar.mast.policy.triggers.incident.IncidentFixtures.context
import dev.nightjar.mast.policy.triggers.incident.IncidentFixtures.incident
import kotlinx.coroutines.test.runTest
import org.junit.Test

class IncidentOverlaysTest {

    private fun planned(reactions: List<Reaction>): List<ReactiveOverlay> =
        reactions.filterIsInstance<Reaction.Planned>().map { it.overlay }

    @Test
    fun aLikelyAttackAtLockdownWithTheOptInSetsAirplaneModeForTheWholePhone() = runTest {
        val overlays = IncidentOverlays()

        val reactions = overlays.onIncident(incident(sims = setOf(SIM1)), context(Level.LOCKDOWN))

        val overlay = planned(reactions).single()
        assertThat(overlay.feature).isEqualTo(ReactiveFeature.RADIO_OFF)
        assertThat(overlay.sim).isNull()
        assertThat(overlay.startMs).isEqualTo(NOW)
        val merged = overlays.overlaysAt(NOW).single()
        assertThat(merged.sim).isNull()
        assertThat(merged.values).containsExactly("radio_kill_switch", FeatureValue.On)
        assertThat(merged.end).isEqualTo(OverlayEnd.WhileTriggerActive)
        assertThat(merged.activeFor(SIM0, NOW)).isTrue()
        assertThat(merged.activeFor(SIM1, NOW)).isTrue()
    }

    @Test
    fun withoutTheOptInNothingStarts() = runTest {
        val overlays = IncidentOverlays()

        val reactions = overlays.onIncident(incident(), context(Level.LOCKDOWN, radioOffOptedIn = false))

        assertThat(reactions).isEmpty()
        assertThat(overlays.overlaysAt(NOW)).isEmpty()
    }

    @Test
    fun onlyLockdownStartsIt() = runTest {
        for (level in listOf(Level.WATCH, Level.GUARD, null)) {
            val overlays = IncidentOverlays()

            val reactions = overlays.onIncident(incident(), context(level))

            assertThat(reactions).isEmpty()
            assertThat(overlays.overlaysAt(NOW)).isEmpty()
        }
    }

    @Test
    fun onlyALikelyAttackStartsIt() = runTest {
        for (verdict in listOf(Verdict.INFO, Verdict.WORTH_A_LOOK)) {
            val overlays = IncidentOverlays()

            assertThat(overlays.onIncident(incident(verdict = verdict), context(Level.LOCKDOWN))).isEmpty()
        }
    }

    @Test
    fun aClosedIncidentStartsNothing() = runTest {
        assertThat(IncidentOverlays().onIncident(incident(open = false), context(Level.LOCKDOWN))).isEmpty()
    }

    @Test
    fun theLevelOfADifferentSimDoesNotStartIt() = runTest {
        val onlyOtherSimInLockdown = context(Level.LOCKDOWN, sims = listOf(SIM1))

        assertThat(IncidentOverlays().onIncident(incident(sims = setOf(SIM0)), onlyOtherSimInLockdown)).isEmpty()
    }

    @Test
    fun noOtherIncidentTypeStartsAnyOtherProtectionByItself() = runTest {
        val types = listOf(
            IncidentType.SIM_ID_REQUESTED,
            IncidentType.LOCKED_OUT,
            IncidentType.MODEM_CRASHED,
            IncidentType.SERVICE_DROPPED,
            IncidentType.FORCED_2G,
        )
        for (type in types) {
            val overlays = IncidentOverlays()

            val reactions = overlays.onIncident(incident(type = type), context(Level.LOCKDOWN, radioOffOptedIn = false))

            assertThat(reactions).isEmpty()
            assertThat(overlays.overlaysAt(NOW)).isEmpty()
        }
    }

    @Test
    fun aSecondReportOfTheSameIncidentAddsNothing() = runTest {
        val overlays = IncidentOverlays()
        overlays.onIncident(incident(id = 1), context(Level.LOCKDOWN))

        val again = overlays.onIncident(incident(id = 1), context(Level.LOCKDOWN))

        val skipped = again.single() as Reaction.Skipped
        assertThat(skipped.reason).isEqualTo(ReactionSkip.ALREADY_HANDLED)
        assertThat(overlays.active.value).hasSize(1)
    }

    @Test
    fun aNewIncidentGetsItsOwnOverlay() = runTest {
        val overlays = IncidentOverlays()

        overlays.onIncident(incident(id = 1), context(Level.LOCKDOWN))
        overlays.onIncident(incident(id = 2), context(Level.LOCKDOWN))

        assertThat(overlays.active.value.map { it.incidentId }).containsExactly(IncidentId(1), IncidentId(2))
    }

    @Test
    fun backToNormalEndsTheOverlayOfThatIncidentOnly() = runTest {
        val overlays = IncidentOverlays()
        overlays.onIncident(incident(id = 1), context(Level.LOCKDOWN))
        overlays.onIncident(incident(id = 2), context(Level.LOCKDOWN))

        val ended = overlays.onIncidentClosed(IncidentId(1), NOW + 1_000L)

        assertThat(ended.map { it.incidentId }).containsExactly(IncidentId(1))
        assertThat(overlays.active.value.map { it.incidentId }).containsExactly(IncidentId(2))
    }

    @Test
    fun anIncidentThatClosedAndOpensAgainStartsAgain() = runTest {
        val overlays = IncidentOverlays()
        overlays.onIncident(incident(id = 1), context(Level.LOCKDOWN))
        overlays.onIncidentClosed(IncidentId(1), NOW + 1_000L)

        val reactions = overlays.onIncident(incident(id = 1), context(Level.LOCKDOWN, nowMs = NOW + 2_000L))

        assertThat(planned(reactions)).hasSize(1)
    }

    @Test
    fun anOverlayWithoutABackToNormalEndsAfterTheLongestAge() = runTest {
        val overlays = IncidentOverlays()
        overlays.onIncident(incident(id = 1), context(Level.LOCKDOWN))
        val last = NOW + IncidentOverlays.MAX_AGE_MS

        assertThat(overlays.overlaysAt(last - 1)).hasSize(1)
        assertThat(overlays.overlaysAt(last)).isEmpty()

        // The next report of any incident removes it from the active list.
        overlays.onIncident(incident(id = 2), context(Level.LOCKDOWN, nowMs = last))
        assertThat(overlays.active.value.map { it.incidentId }).containsExactly(IncidentId(2))
    }

    @Test
    fun tooManyOverlaysAreNotAdded() = runTest {
        val overlays = IncidentOverlays()
        for (id in 1..IncidentOverlays.MAX_OVERLAYS) overlays.onIncident(incident(id = id.toLong()), context(Level.LOCKDOWN))

        val reactions = overlays.onIncident(incident(id = 1_000L), context(Level.LOCKDOWN))

        assertThat((reactions.single() as Reaction.Skipped).reason).isEqualTo(ReactionSkip.LIMIT)
        assertThat(overlays.active.value).hasSize(IncidentOverlays.MAX_OVERLAYS)
    }

    @Test
    fun aDeviceWideIncidentUsesTheDeviceLevel() = runTest {
        val overlays = IncidentOverlays()
        val deviceContext = IncidentFixtures.context(Level.LOCKDOWN, sims = listOf(SimSlot.DEVICE))

        val reactions = overlays.onIncident(incident(sims = setOf(SimSlot.DEVICE)), deviceContext)

        assertThat(planned(reactions)).hasSize(1)
    }
}
