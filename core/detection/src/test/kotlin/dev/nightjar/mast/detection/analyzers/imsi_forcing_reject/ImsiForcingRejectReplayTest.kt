package dev.nightjar.mast.detection.analyzers.imsi_forcing_reject

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.analyzers.support.FixtureReplay
import dev.nightjar.mast.detection.analyzers.support.ReplayResult
import dev.nightjar.mast.detection.analyzers.support.activationInputs
import dev.nightjar.mast.detection.analyzers.support.checkUnavailableStates
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import dev.nightjar.mast.detection.analyzers.support.unavailableReasonKey
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import org.junit.Test

/**
 * Replay tests of the identity-forcing reject detector on its fixtures. The fixtures replay through
 * the real SIM lane with a timer tick before each event, as the app does, so the 2 minute window
 * runs out on time. The gate test uses the flag replay, which checks the gates. Synthetic data only.
 */
class ImsiForcingRejectReplayTest {
    private val flags = FixtureReplay(STEM)
    private val analyzer = flags.compiled

    private fun replay(name: String): ReplayResult = replayFixture(analyzer, DETECTOR, name)

    @Test
    fun `every fixture replays to its expected findings`() {
        val names = flags.fixtureNames()
        assertThat(names).containsAtLeast(
            "gsm_synch_failure_reject",
            "oem_reject_counter_reset",
            "reject_after_imsi_request",
            "reject_without_identity_request",
            "reject_5g_after_suci_request",
            "reject_after_identity_window",
            "reject_after_imei_request",
            "detach_reattach_not_required",
            "detach_reattach_unknown",
            "reject_cause_not_known",
            "low_confidence_reject",
            "reject_in_attach_window",
            "framework_limited_service_only",
            "reject_then_limited_service",
            "limited_service_after_imsi_request",
            "reject_while_service_lost",
            "searching_and_emergency_only_ignored",
        )
        // replayFixture compares the findings with the expected file, in order.
        names.forEach { replay(it) }
    }

    @Test
    fun `a 2G synch failure reject and an OEM counter reset give nothing`() {
        assertThat(replay("gsm_synch_failure_reject").findings).isEmpty()
        assertThat(replay("oem_reject_counter_reset").findings).isEmpty()
    }

    @Test
    fun `a forcing reject 20 seconds after an IMSI request is strong`() {
        val finding = replay("reject_after_imsi_request").findings.single()

        assertThat(finding.reason).isEqualTo("reject_after_identity_request")
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.LOCKED_OUT)
    }

    @Test
    fun `a forcing reject with no identity request before it gives no finding`() {
        for (name in listOf("reject_without_identity_request", "reject_after_identity_window", "reject_after_imei_request")) {
            assertThat(replay(name).findings).isEmpty()
        }
        assertThat(analyzer.descriptor.signals.map { it.key })
            .containsExactly("reject_after_identity_request", "limited_service")
    }

    @Test
    fun `a 5G reject with cause 27 after a concealed identity request is strong`() {
        assertThat(replay("reject_5g_after_suci_request").findings.single().signalClass).isEqualTo(SignalClass.STRONG)
    }

    @Test
    fun `only a detach with re-attach not required counts`() {
        assertThat(replay("detach_reattach_not_required").findings).isEmpty()
        assertThat(replay("detach_reattach_unknown").findings).isEmpty()
    }

    @Test
    fun `an unknown cause and a low confidence reject give nothing`() {
        assertThat(replay("reject_cause_not_known").findings).isEmpty()
        assertThat(replay("low_confidence_reject").stats.belowConfidence).isEqualTo(1)
    }

    @Test
    fun `a reject in the attach window gives no finding and the gates stay`() {
        assertThat(flags.run("reject_in_attach_window")).isEmpty()
        assertThat(flags.descriptor.gates)
            .containsExactly(GateId.ATTACH_WINDOW, GateId.ROAMING_FOREIGN_PLMN, GateId.SECOND_SIM_WITNESS)
    }

    @Test
    fun `on tier 5 one limited service report gives one information row for each loss`() {
        val findings = replay("framework_limited_service_only").findings

        assertThat(findings).hasSize(2)
        for (finding in findings) {
            assertThat(finding.reason).isEqualTo("limited_service")
            assertThat(finding.signalClass).isEqualTo(SignalClass.CORROBORATION)
            assertThat(finding.incidentType).isEqualTo(IncidentType.INFO_ONLY)
        }
    }

    @Test
    fun `the strong reject finding keeps its class and the limited service row is added`() {
        val afterReject = replay("reject_then_limited_service").findings
        assertThat(afterReject.map { it.signalClass }).containsExactly(SignalClass.CORROBORATION)

        val inWindow = replay("limited_service_after_imsi_request").findings
        assertThat(inWindow.map { it.reason })
            .containsExactly("limited_service", "reject_after_identity_request").inOrder()
        assertThat(inWindow.last().signalClass).isEqualTo(SignalClass.STRONG)

        val serviceLost = replay("reject_while_service_lost").findings
        assertThat(serviceLost.map { it.reason }).containsExactly("limited_service")
    }

    @Test
    fun `searching, emergency only and no service reports give nothing`() {
        assertThat(replay("searching_and_emergency_only_ignored").findings).isEmpty()
    }

    @Test
    fun `the analyzer runs on every tier and needs only the registration state`() {
        val descriptor = checkUnavailableStates(analyzer, DETECTOR)
        assertThat(descriptor.requires.all.map { it.value }).containsExactly("obs.reg.state")
        assertThat(descriptor.optional.map { it.value }).containsExactly("obs.nas.reject", "obs.nas.identity_request")

        // Tier 5: no reject causes and no identity requests. The limited service path still runs.
        val optional = descriptor.optional.map { it.value }
        val tier5 = activationInputs(descriptor, optional.associateWith { AvailabilityStatus.UNAVAILABLE })
        assertThat(ActivationPlanner.evaluate(listOf(analyzer), tier5).activeIds).containsExactly(descriptor.id)

        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5)
        assertThat(unavailableReasonKey(descriptor)).isEqualTo("imsi_forcing_reject_unavailable_cause")
        assertThat(flags.strings["imsi_forcing_reject_unavailable_cause"]).isEqualTo("Not available on this phone")
    }

    private companion object {
        const val STEM = "imsi-forcing-reject"
        const val DETECTOR = "imsi_forcing_reject"
    }
}
