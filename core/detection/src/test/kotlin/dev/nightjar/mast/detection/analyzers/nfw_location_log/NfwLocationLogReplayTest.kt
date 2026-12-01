package dev.nightjar.mast.detection.analyzers.nfw_location_log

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

/** Replay tests of the network location delivery log analyzer on its fixtures. */
class NfwLocationLogReplayTest {
    @Test
    fun `every fixture replays to its expected findings`() {
        val names = Replay.fixtureNames()
        assertThat(names).containsAtLeast(
            "control_plane_delivered",
            "emergency_mode",
            "refused",
            "other_requests",
            "carrier_during_emergency_session",
        )
        for (name in names) {
            val fixture = Replay.fixture(name)
            assertWithMessage(name).that(Replay.run(fixture).map(Replay::asExpected))
                .containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `a delivered control plane request outside an emergency makes a medium finding`() {
        val finding = Replay.run("control_plane_delivered").single()

        assertThat(finding.reason).isEqualTo("network_location_delivered")
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.LOCATION_REQUESTED)
    }

    @Test
    fun `the same request in emergency mode makes no finding`() {
        assertThat(Replay.run("emergency_mode")).isEmpty()
    }

    @Test
    fun `a refused request makes no finding and its row text says request refused`() {
        assertThat(Replay.run("refused")).isEmpty()
        assertThat(Replay.strings["nfw_location_log_refused"]).isEqualTo("Request refused")
    }

    @Test
    fun `app and OEM requests and low confidence records make nothing`() {
        assertThat(Replay.run("other_requests")).isEmpty()
    }

    @Test
    fun `a carrier request during an emergency call makes no finding`() {
        assertThat(Replay.descriptor.quietDuringEmergencyCall).isTrue()
        assertThat(Replay.run("carrier_during_emergency_session")).isEmpty()
        assertThat(Replay.run("control_plane_delivered").single().gatesEvaluated).isEmpty()
    }

    @Test
    fun `a missing required capability blocks the analyzer and each tier state has its reason text`() {
        val descriptor = Replay.descriptor
        val required = descriptor.requires.all
        assertThat(required).isNotEmpty()

        val active = ActivationPlanner.evaluate(listOf(Replay.compiled), Replay.inputs(required))
        assertThat(active.activeIds).containsExactly(descriptor.id)

        for (missing in required) {
            for (status in listOf(AvailabilityStatus.UNAVAILABLE, AvailabilityStatus.NEEDS_INSTALL, AvailabilityStatus.UNVERIFIED)) {
                val inputs = Replay.inputs(required - missing, setOf(missing), status)
                val report = ActivationPlanner.evaluate(listOf(Replay.compiled), inputs)
                assertWithMessage("$missing $status").that(report.activeIds).isEmpty()
                assertThat(report.of(descriptor.id)?.blockers?.map { it.reason to it.subject })
                    .contains(BlockReason.CAPABILITY_UNAVAILABLE to missing.value)
            }
        }

        // Every tier has the framework record. Where the hook-free path gives no data, the row
        // asks for LSPosed.
        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5)
        assertThat(descriptor.unavailable.map { it.state })
            .containsExactly(UnavailableState.NEEDS_INSTALL, UnavailableState.UNAVAILABLE, UnavailableState.UNVERIFIED)
        val needsInstall = descriptor.unavailable.single { it.state == UnavailableState.NEEDS_INSTALL }
        assertThat(Replay.strings[needsInstall.reason.value.removePrefix("@string/")]).isEqualTo("Needs LSPosed")
        for (entry in descriptor.unavailable) {
            val name = entry.reason.value.removePrefix("@string/")
            assertThat(name).startsWith("nfw_location_log_unavailable_")
            assertWithMessage(name).that(Replay.stringNames).contains(name)
        }
    }
}
