package dev.nightjar.mast.detection.analyzers.ni_supl_init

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

/** Replay tests of the network-started SUPL INIT analyzer on its fixtures. */
class NiSuplInitReplayTest {
    @Test
    fun `every fixture replays to its expected findings`() {
        val names = Replay.fixtureNames()
        assertThat(names).containsAtLeast("during_emergency_call", "nfw_supl_request", "phone_started_session")
        for (name in names) {
            val fixture = Replay.fixture(name)
            assertWithMessage(name).that(Replay.run(fixture).map(Replay::asExpected))
                .containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `a SUPL INIT request outside an emergency makes a medium finding without a fired gate`() {
        val finding = Replay.run("nfw_supl_request").single()
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.LOCATION_REQUESTED)
        assertThat(finding.gatesEvaluated).isEmpty()
    }

    @Test
    fun `during an emergency call the analyzer is quiet`() {
        assertThat(Replay.descriptor.quietDuringEmergencyCall).isTrue()
        assertThat(Replay.descriptor.gates).isEmpty()
        assertThat(Replay.run("during_emergency_call")).isEmpty()
    }

    @Test
    fun `a network-started SUPL session in the location record makes a medium finding`() {
        val finding = Replay.run("nfw_supl_request").single()
        assertThat(finding.reason).isEqualTo("supl_init_location_request")
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
    }

    @Test
    fun `phone-started sessions, other protocols and low confidence requests make nothing`() {
        assertThat(Replay.run("phone_started_session")).isEmpty()
    }

    @Test
    fun `the analyzer needs the location record and the missing state has its reason text`() {
        val descriptor = Replay.descriptor
        val all = descriptor.requires.all
        assertThat(descriptor.requires.any).isEmpty()
        assertThat(all).hasSize(1)

        assertThat(ActivationPlanner.evaluate(listOf(Replay.compiled), Replay.inputs(all)).activeIds)
            .containsExactly(descriptor.id)
        // Without the location record, the capability is a reason and the analyzer is not scheduled.
        for (status in listOf(AvailabilityStatus.UNAVAILABLE, AvailabilityStatus.NEEDS_INSTALL, AvailabilityStatus.UNVERIFIED)) {
            val report = ActivationPlanner.evaluate(listOf(Replay.compiled), Replay.inputs(emptySet(), all, status))
            assertWithMessage("$status").that(report.activeIds).isEmpty()
            assertThat(report.of(descriptor.id)?.blockers?.map { it.reason to it.subject })
                .containsAtLeastElementsIn(all.map { BlockReason.CAPABILITY_UNAVAILABLE to it.value })
        }

        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5)
        assertThat(descriptor.unavailable.map { it.state }).containsExactly(UnavailableState.UNAVAILABLE)
        for (entry in descriptor.unavailable) {
            val name = entry.reason.value.removePrefix("@string/")
            assertThat(name).startsWith("ni_supl_init_unavailable_")
            assertWithMessage(name).that(Replay.stringNames).contains(name)
        }
    }
}
