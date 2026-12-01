package dev.nightjar.mast.detection.analyzers.silent_call

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.UnavailableState
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import org.junit.Test

/** Replay tests of the silent call analyzer on its fixtures. */
class SilentCallReplayTest {
    @Test
    fun `every fixture replays to its expected findings`() {
        val names = Replay.fixtureNames()
        assertThat(names).containsAtLeast(
            "pre_alert_releases",
            "outgoing_call",
            "rang_before_release",
            "releases_far_apart",
            "emergency_callbacks",
        )
        for (name in names) {
            val fixture = Replay.fixture(name)
            assertWithMessage(name).that(Replay.run(fixture).map(Replay::asExpected))
                .containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `three incoming calls released before ringing in eight minutes make a medium finding`() {
        val fixture = Replay.fixture("pre_alert_releases")
        val finding = Replay.run(fixture).single()

        assertThat(finding.reason).isEqualTo("silent_call_pattern")
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.LOCATION_REQUESTED)
        assertThat(finding.tsElapsedNs).isEqualTo(fixture.events.events.last().ts_elapsed_ns)
    }

    @Test
    fun `the three calls must all come within ten minutes of the first`() {
        assertThat(Replay.run("releases_in_eight_minutes")).hasSize(1)
        // Gaps of 6 minutes each, but 12 minutes in all.
        assertThat(Replay.run("releases_over_twelve_minutes")).isEmpty()
    }

    @Test
    fun `an outgoing call makes nothing`() {
        assertThat(Replay.run("outgoing_call")).isEmpty()
    }

    @Test
    fun `missed calls, releases far apart and emergency callbacks make nothing`() {
        assertThat(Replay.run("rang_before_release")).isEmpty()
        assertThat(Replay.run("releases_far_apart")).isEmpty()
        assertThat(Replay.run("emergency_callbacks")).isEmpty()
    }

    @Test
    fun `a missing call state source blocks the analyzer and each tier state has its reason text`() {
        val descriptor = Replay.descriptor
        val required = descriptor.requires.all
        assertThat(required).isNotEmpty()

        val active = ActivationPlanner.evaluate(listOf(Replay.compiled), Replay.inputs(required))
        assertThat(active.activeIds).containsExactly(descriptor.id)

        for (missing in required) {
            for (status in listOf(AvailabilityStatus.UNAVAILABLE, AvailabilityStatus.NEEDS_PERMISSION, AvailabilityStatus.UNVERIFIED)) {
                val inputs = Replay.inputs(required - missing, setOf(missing), status)
                val report = ActivationPlanner.evaluate(listOf(Replay.compiled), inputs)
                assertWithMessage("$missing $status").that(report.activeIds).isEmpty()
                assertThat(report.of(descriptor.id)?.blockers?.map { it.reason to it.subject })
                    .contains(BlockReason.CAPABILITY_UNAVAILABLE to missing.value)
            }
            // A reduced source (framework only, on T4 and T5) still runs the analyzer.
            val reduced = Replay.inputs(required - missing, setOf(missing), AvailabilityStatus.DEGRADED)
            assertThat(ActivationPlanner.evaluate(listOf(Replay.compiled), reduced).activeIds).containsExactly(descriptor.id)
        }

        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5)
        assertThat(descriptor.unavailable.map { it.state }).containsExactly(
            UnavailableState.UNAVAILABLE,
            UnavailableState.NEEDS_PERMISSION,
            UnavailableState.DEGRADED,
            UnavailableState.UNVERIFIED,
        )
        for (entry in descriptor.unavailable) {
            val name = entry.reason.value.removePrefix("@string/")
            assertThat(name).startsWith("silent_call_unavailable_")
            assertWithMessage(name).that(Replay.stringNames).contains(name)
        }
    }
}
