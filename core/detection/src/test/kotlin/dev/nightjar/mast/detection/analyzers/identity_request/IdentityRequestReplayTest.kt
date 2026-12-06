package dev.nightjar.mast.detection.analyzers.identity_request

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.analyzers.support.activationInputs
import dev.nightjar.mast.detection.analyzers.support.checkUnavailableStates
import dev.nightjar.mast.detection.analyzers.support.unavailableReasonKey
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.Blocker
import org.junit.Test

/**
 * Replay tests of the identity request state machine on its fixtures. The fixtures are normalized
 * events in the form that the modem log map and the radio HAL give. Synthetic data only.
 */
class IdentityRequestReplayTest {
    @Test
    fun `every fixture replays to its expected findings`() {
        val names = Replay.fixtureNames()
        assertThat(names).containsAtLeast(
            "imsi_request_in_attach_window",
            "suci_request_after_security_mode",
            "imsi_request_without_attach_home",
            "imsi_request_late_after_attach_request",
            "imsi_request_inside_attach",
            "registration_without_identity_request",
            "identity_then_drop_roaming",
            "identity_then_reject_home",
            "identity_then_reject_home_unknown",
            "hal3_imsi_request_without_attach",
            "device_identity_request_is_ignored",
            "gsm_request_without_type",
            "low_confidence_request",
            "imsi_request_in_emergency_call",
            "request_without_followup",
            "hal3_disclosure_in_attach_request",
            "hal3_disclosure_in_detach_request",
            "hal3_identity_response_after_registration",
        )
        for (name in names) {
            val fixture = Replay.fixture(name)
            assertWithMessage(name).that(Replay.run(fixture).map(Replay::asExpected))
                .containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `an identity request inside the attach window carries the fired attach gate`() {
        val finding = Replay.run("imsi_request_in_attach_window").single()

        assertThat(finding.reason).isEqualTo("without_attach")
        assertThat(finding.gateResult(GateId.ATTACH_WINDOW)?.fired).isTrue()
        assertThat(Replay.descriptor.gates)
            .containsExactly(GateId.ATTACH_WINDOW, GateId.ROAMING_FOREIGN_PLMN)
    }

    @Test
    fun `an identity request after a passed security mode command is an after-security finding`() {
        val fixture = Replay.fixture("suci_request_after_security_mode")
        val finding = Replay.run(fixture).single()

        assertThat(finding.reason).isEqualTo("after_auth")
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_ID_REQUESTED)
        assertThat(finding.tsElapsedNs).isEqualTo(fixture.events.events.last().ts_elapsed_ns)
        assertThat(finding.gateResult(GateId.ATTACH_WINDOW)?.fired).isFalse()
    }

    @Test
    fun `an IMSI request with no attach request on the home network is strong`() {
        for (name in listOf("imsi_request_without_attach_home", "imsi_request_late_after_attach_request")) {
            val finding = Replay.run(name).single()

            assertWithMessage(name).that(finding.reason).isEqualTo("without_attach")
            assertWithMessage(name).that(finding.signalClass).isEqualTo(SignalClass.STRONG)
            assertWithMessage(name).that(finding.gateResult(GateId.ATTACH_WINDOW)?.fired).isFalse()
        }
    }

    @Test
    fun `an identity request then a drop while roaming is medium`() {
        val finding = Replay.run("identity_then_drop_roaming").single()

        assertThat(finding.reason).isEqualTo("identify_then_drop_roaming")
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
    }

    @Test
    fun `an identity request then a reject is strong only on a known home network`() {
        assertThat(Replay.run("identity_then_reject_home").single().signalClass).isEqualTo(SignalClass.STRONG)

        val unknown = Replay.run("identity_then_reject_home_unknown").single()
        assertThat(unknown.reason).isEqualTo("identify_then_drop_roaming")
        assertThat(unknown.signalClass).isEqualTo(SignalClass.MEDIUM)
    }

    @Test
    fun `a radio HAL identity request runs through the same state machine`() {
        val fixture = Replay.fixture("hal3_imsi_request_without_attach")
        val finding = Replay.run(fixture).single()

        assertThat(fixture.events.events.single().source.name).isEqualTo("SOURCE_HAL3")
        assertThat(finding.reason).isEqualTo("without_attach")
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
    }

    @Test
    fun `usual attaches, device identity requests, untyped and low confidence requests give nothing`() {
        for (name in listOf(
            "imsi_request_inside_attach",
            "registration_without_identity_request",
            "device_identity_request_is_ignored",
            "gsm_request_without_type",
            "low_confidence_request",
        )) {
            assertWithMessage(name).that(Replay.run(name)).isEmpty()
        }
    }

    @Test
    fun `during an emergency call the analyzer is quiet`() {
        assertThat(Replay.descriptor.quietDuringEmergencyCall).isTrue()
        assertThat(Replay.run("imsi_request_in_emergency_call")).isEmpty()
    }

    @Test
    fun `fifty events with no follow-up give one information finding`() {
        val finding = Replay.run("request_without_followup").single()

        assertThat(finding.reason).isEqualTo("no_followup")
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_ID_REQUESTED)
    }

    @Test
    fun `without an identity request source the analyzer is not scheduled and shows its reason`() {
        val descriptor = checkUnavailableStates(Replay.compiled, DETECTOR)
        val analyzer = Replay.compiled
        val sources = descriptor.requires.any.map { it.value }
        assertThat(sources).containsExactly("obs.nas.identity_request", "obs.hal3.identifier_disclosure")

        // Tier 4: no modem logs at all, only the radio HAL disclosures and the Android state.
        val modemLogs = listOf("obs.nas.identity_request") + descriptor.optional.map { it.value }
        val tier4 = activationInputs(descriptor, modemLogs.associateWith { AvailabilityStatus.UNAVAILABLE })
        assertThat(ActivationPlanner.evaluate(listOf(analyzer), tier4).activeIds).containsExactly(descriptor.id)

        // Tier 5: neither source.
        val tier5 = activationInputs(descriptor, sources.associateWith { AvailabilityStatus.UNAVAILABLE })
        val activation = ActivationPlanner.evaluate(listOf(analyzer), tier5).of(descriptor.id)
        assertThat(activation?.active).isFalse()
        for (id in sources) {
            assertThat(activation?.blockers).contains(Blocker(BlockReason.CAPABILITY_UNAVAILABLE, id))
        }

        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3, Tier.T4)
        assertThat(unavailableReasonKey(descriptor)).isEqualTo("identity_request_unavailable_logs")
        assertThat(Replay.strings["identity_request_unavailable_logs"]).isEqualTo("Unavailable on this phone")
    }

    @Test
    fun `on tier 4 the phone's own attach and detach disclosures give nothing`() {
        assertThat(Replay.run("hal3_disclosure_in_attach_request")).isEmpty()
        assertThat(Replay.run("hal3_disclosure_in_detach_request")).isEmpty()
    }

    @Test
    fun `on tier 4 an identity response after Android reports registration is after security`() {
        val finding = Replay.run("hal3_identity_response_after_registration").single()

        assertThat(finding.reason).isEqualTo("after_auth")
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
    }

    private companion object {
        const val DETECTOR = "identity_request"
    }
}
