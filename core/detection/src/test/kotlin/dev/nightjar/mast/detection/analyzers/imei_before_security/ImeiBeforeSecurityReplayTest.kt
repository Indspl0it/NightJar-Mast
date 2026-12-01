package dev.nightjar.mast.detection.analyzers.imei_before_security

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.analyzers.support.AnalyzerFixtures
import dev.nightjar.mast.detection.analyzers.support.AnalyzerReplay
import dev.nightjar.mast.detection.analyzers.support.ReplayWorld
import dev.nightjar.mast.detection.analyzers.support.activationInputs
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import dev.nightjar.mast.detection.analyzers.support.resourceName
import dev.nightjar.mast.detection.analyzers.support.unavailableReasonKey
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.Blocker
import nightjar.contract.v1.SecurityState
import org.junit.Test

/**
 * Replay tests of the device identity (IMEI or IMEISV) request detector on its fixtures. Synthetic
 * data only.
 */
class ImeiBeforeSecurityReplayTest {
    @Test
    fun `every fixture replays to its expected findings`() {
        val names = Replay.fixtureNames()
        assertThat(names).containsAtLeast(
            "imeisv_in_5g_security_mode",
            "lte_imei_request_dropped_unprotected",
            "lte_imei_request_with_tracked_security_state",
            "hal3_imei_disclosure_without_security",
            "imeisv_request_during_authentication",
            "imei_request_after_security",
            "imei_request_security_unknown",
            "imsi_request_before_security",
            "gsm_ciphering_asks_for_imeisv",
            "gsm_request_without_type",
            "imei_request_in_attach_window",
            "imei_request_in_emergency_call",
            "low_confidence_request",
        )
        // The tracked security state fixture needs a SIM context; its own test replays it.
        for (name in names - TRACKED_STATE) {
            val fixture = Replay.fixture(name)
            assertWithMessage(name).that(Replay.run(fixture).map(Replay::asExpected))
                .containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `an IMEISV request inside a 5G security mode command gives nothing`() {
        assertThat(Replay.run("imeisv_in_5g_security_mode")).isEmpty()
    }

    @Test
    fun `an unprotected LTE IMEI request before security is strong`() {
        val fixture = Replay.fixture("lte_imei_request_dropped_unprotected")
        val finding = Replay.run(fixture).single()

        assertThat(finding.reason).isEqualTo("imei_requested_pre_security")
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_ID_REQUESTED)
        assertThat(finding.gateResult(GateId.ATTACH_WINDOW)?.fired).isFalse()
        assertThat(finding.tsElapsedNs).isEqualTo(fixture.events.events.single().ts_elapsed_ns)
    }

    @Test
    fun `an IMEI request with no event state uses the tracked security state`() {
        val none = ReplayWorld(replaySimContext().copy(securityState = SecurityState.SECURITY_STATE_NONE))
        val finding = replayFixture(Replay.compiled, DETECTOR, TRACKED_STATE, none).findings.single()
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)

        // The same request after security mode, or with no known state, gives nothing.
        val fixture = AnalyzerFixtures.read(DETECTOR, TRACKED_STATE)
        val secure = ReplayWorld(replaySimContext().copy(securityState = SecurityState.SECURITY_STATE_NAS_SECURE))
        assertThat(AnalyzerReplay(Replay.compiled, secure).run(fixture).findings).isEmpty()
        assertThat(AnalyzerReplay(Replay.compiled, ReplayWorld()).run(fixture).findings).isEmpty()
        assertThat(Replay.run(fixture)).isEmpty()
    }

    @Test
    fun `a radio HAL IMEI disclosure with no security is emitted`() {
        val fixture = Replay.fixture("hal3_imei_disclosure_without_security")
        val finding = Replay.run(fixture).single()

        assertThat(fixture.events.events.single().source.name).isEqualTo("SOURCE_HAL3")
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
    }

    @Test
    fun `a 2G ciphering command that asks for the IMEISV is normal and gives nothing`() {
        assertThat(Replay.run("gsm_ciphering_asks_for_imeisv")).isEmpty()
        assertThat(Replay.descriptor.signals.map { it.key }).containsExactly("imei_requested_pre_security")
    }

    @Test
    fun `requests after security, with unknown state, for the SIM identity or untyped give nothing`() {
        for (name in listOf(
            "imei_request_after_security",
            "imei_request_security_unknown",
            "imsi_request_before_security",
            "gsm_request_without_type",
            "low_confidence_request",
        )) {
            assertWithMessage(name).that(Replay.run(name)).isEmpty()
        }
    }

    @Test
    fun `the attach window gate fires and the finding is kept`() {
        val attach = Replay.run("imei_request_in_attach_window").single()
        assertThat(attach.gateResult(GateId.ATTACH_WINDOW)?.fired).isTrue()

        assertThat(Replay.descriptor.gates)
            .containsExactly(GateId.ATTACH_WINDOW, GateId.ROAMING_FOREIGN_PLMN)
    }

    @Test
    fun `during an emergency call the analyzer is quiet`() {
        assertThat(Replay.descriptor.quietDuringEmergencyCall).isTrue()
        assertThat(Replay.run("imei_request_in_emergency_call")).isEmpty()
    }

    @Test
    fun `with neither identity request source the analyzer is not scheduled and shows its reason`() {
        val descriptor = Replay.descriptor
        val analyzer = Replay.compiled
        val sources = descriptor.requires.any.map { it.value }
        assertThat(sources).containsExactly("obs.nas.identity_request", "obs.hal3.identifier_disclosure")

        val all = ActivationPlanner.evaluate(listOf(analyzer), activationInputs(descriptor))
        assertThat(all.activeIds).containsExactly(descriptor.id)

        // One source is enough: modem logs alone (tiers 1 to 3) or the radio HAL alone (tier 4).
        for (missing in sources) {
            val one = activationInputs(descriptor, mapOf(missing to AvailabilityStatus.UNAVAILABLE))
            assertWithMessage("only $missing missing")
                .that(ActivationPlanner.evaluate(listOf(analyzer), one).activeIds).containsExactly(descriptor.id)
        }

        // Tier 5: no source at all.
        for (status in listOf(AvailabilityStatus.UNAVAILABLE, AvailabilityStatus.UNVERIFIED)) {
            val none = activationInputs(descriptor, sources.associateWith { status })
            val activation = ActivationPlanner.evaluate(listOf(analyzer), none).of(descriptor.id)
            assertWithMessage("both $status").that(activation?.active).isFalse()
            for (id in sources) {
                assertThat(activation?.blockers).contains(Blocker(BlockReason.CAPABILITY_UNAVAILABLE, id))
            }
        }

        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3, Tier.T4)
        assertThat(unavailableReasonKey(descriptor)).isEqualTo("imei_before_security_unavailable_logs")
        assertThat(Replay.strings["imei_before_security_unavailable_logs"]).isEqualTo("Not available on this phone")
        for (reason in descriptor.unavailable) {
            assertThat(reason.resourceName).startsWith("imei_before_security_unavailable_")
            assertWithMessage(reason.resourceName).that(Replay.stringNames).contains(reason.resourceName)
        }
    }

    private companion object {
        const val DETECTOR = "imei_before_security"
        const val TRACKED_STATE = "lte_imei_request_with_tracked_security_state"
    }
}
