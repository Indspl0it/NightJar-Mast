package dev.nightjar.mast.detection.analyzers.rrlp_outside_emergency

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

/** Replay tests of the RRLP request outside emergency analyzer on its fixtures. */
class RrlpOutsideEmergencyReplayTest {
    @Test
    fun `every fixture replays to its expected findings`() {
        val names = Replay.fixtureNames()
        assertThat(names).containsAtLeast(
            "before_cipher",
            "after_cipher",
            "unknown_cipher_state",
            "stale_cipher_state",
            "emergency_call",
            "not_rrlp",
        )
        for (name in names) {
            val fixture = Replay.fixture(name)
            assertWithMessage(name).that(Replay.run(fixture).map(Replay::asExpected))
                .containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `an RRLP request before ciphering outside an emergency makes a strong finding`() {
        val finding = Replay.run("before_cipher").single()
        assertThat(finding.reason).isEqualTo("rrlp_request_before_cipher")
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.LOCATION_REQUESTED)
        assertThat(finding.gatesEvaluated).isEmpty()
    }

    @Test
    fun `an RRLP request after ciphering makes a medium finding`() {
        val finding = Replay.run("after_cipher").single()
        assertThat(finding.reason).isEqualTo("rrlp_request_after_cipher")
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
    }

    @Test
    fun `during an emergency call the analyzer is quiet`() {
        assertThat(Replay.descriptor.quietDuringEmergencyCall).isTrue()
        assertThat(Replay.descriptor.gates).isEmpty()
        assertThat(Replay.run("emergency_call")).isEmpty()
    }

    @Test
    fun `a forgotten or expired ciphering state never reads as not ciphered`() {
        assertThat(Replay.run("unknown_cipher_state").map { it.signalClass })
            .containsExactly(SignalClass.STRONG, SignalClass.MEDIUM).inOrder()
        assertThat(Replay.run("stale_cipher_state").single().signalClass).isEqualTo(SignalClass.MEDIUM)
    }

    @Test
    fun `other positioning requests and low confidence requests make nothing`() {
        assertThat(Replay.run("not_rrlp")).isEmpty()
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

        // T1 and T3 wait for research, T2 is full, T4 and T5 have no modem log.
        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3)
        assertThat(descriptor.unavailable.map { it.state })
            .containsExactly(UnavailableState.UNAVAILABLE, UnavailableState.UNVERIFIED)
        for (entry in descriptor.unavailable) {
            val name = entry.reason.value.removePrefix("@string/")
            assertThat(name).startsWith("rrlp_outside_emergency_unavailable_")
            assertWithMessage(name).that(Replay.stringNames).contains(name)
        }
    }
}
