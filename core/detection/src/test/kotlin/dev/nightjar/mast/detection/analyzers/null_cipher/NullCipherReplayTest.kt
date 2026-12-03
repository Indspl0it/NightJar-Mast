package dev.nightjar.mast.detection.analyzers.null_cipher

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
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Layer
import org.junit.Test

/** Replay tests of the null cipher and null integrity detector on its fixtures. Synthetic data only. */
class NullCipherReplayTest {
    @Test
    fun `every fixture replays to its expected findings`() {
        val names = Replay.fixtureNames()
        assertThat(names).containsAtLeast(
            "lte_rrc_integrity_checks",
            "lte_rrc_cipher_from_internal_code",
            "rrc_null_ciphering",
            "rrc_null_ciphering_string",
            "nas_null_integrity_5g",
            "gsm_cipher_mode_without_ciphering",
            "gsm_insecure_a5_2",
            "null_integrity_and_ciphering_anomaly",
            "refused_null_offer",
            "null_ciphering_in_emergency_call",
            "hal3_null_encryption",
            "gsm_ciphering_on",
            "nr_security_mode_without_algorithm",
            "null_ciphering_in_attach_window",
            "low_confidence_null_ciphering",
            "gprs_gea0",
            "umts_uea0",
            "qmi_cipher_state_on",
        )
        for (name in names) {
            val fixture = Replay.fixture(name)
            assertWithMessage(name).that(Replay.run(fixture).map(Replay::asExpected))
                .containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `the LTE radio layer check lines with algorithm 2 give nothing`() {
        assertThat(Replay.run("lte_rrc_integrity_checks")).isEmpty()
    }

    @Test
    fun `the modem cipher code 3 is recorded as EEA2 and gives nothing`() {
        val fixture = Replay.fixture("lte_rrc_cipher_from_internal_code")

        assertThat(fixture.events.events.map { it.security_mode_observed?.enc_alg })
            .containsExactly(CipherAlg.CIPHER_ALG_EEA2, CipherAlg.CIPHER_ALG_EEA2)
        assertThat(Replay.run(fixture)).isEmpty()
    }

    @Test
    fun `a radio layer null cipher with no emergency session is strong`() {
        for (name in listOf("rrc_null_ciphering", "rrc_null_ciphering_string")) {
            val fixture = Replay.fixture(name)
            val finding = Replay.run(fixture).single()

            assertWithMessage(name).that(fixture.events.events.single().security_mode_observed?.layer)
                .isEqualTo(Layer.LAYER_AS)
            assertWithMessage(name).that(finding.reason).isEqualTo("null_security")
            assertWithMessage(name).that(finding.signalClass).isEqualTo(SignalClass.STRONG)
            assertWithMessage(name).that(finding.incidentType).isEqualTo(IncidentType.ENCRYPTION_OFF)
        }
    }

    @Test
    fun `null integrity, the 2G anomalies and a refused null offer are strong`() {
        for (name in listOf(
            "nas_null_integrity_5g",
            "gsm_cipher_mode_without_ciphering",
            "gsm_insecure_a5_2",
            "null_integrity_and_ciphering_anomaly",
            "refused_null_offer",
        )) {
            assertWithMessage(name).that(Replay.run(name).single().signalClass).isEqualTo(SignalClass.STRONG)
        }
    }

    @Test
    fun `during an emergency call the analyzer is quiet`() {
        assertThat(Replay.descriptor.quietDuringEmergencyCall).isTrue()
        assertThat(Replay.descriptor.gates).containsExactly(GateId.ATTACH_WINDOW)
        assertThat(Replay.run("null_ciphering_in_emergency_call")).isEmpty()
    }

    @Test
    fun `a radio HAL report with NEA0 is emitted`() {
        val fixture = Replay.fixture("hal3_null_encryption")

        assertThat(fixture.events.events.single().source.name).isEqualTo("SOURCE_HAL3")
        assertThat(Replay.run(fixture).single().signalClass).isEqualTo(SignalClass.STRONG)
    }

    @Test
    fun `encryption on, an unknown algorithm and a low confidence line give nothing`() {
        for (name in listOf("gsm_ciphering_on", "nr_security_mode_without_algorithm", "low_confidence_null_ciphering")) {
            assertWithMessage(name).that(Replay.run(name)).isEmpty()
        }
    }

    @Test
    fun `GEA0 and UEA0 are null ciphering and strong`() {
        for ((name, alg) in listOf(
            "gprs_gea0" to CipherAlg.CIPHER_ALG_GEA0,
            "umts_uea0" to CipherAlg.CIPHER_ALG_UEA0,
        )) {
            val fixture = Replay.fixture(name)
            assertWithMessage(name).that(fixture.events.events.single().source.name).isEqualTo("SOURCE_HAL3")
            assertWithMessage(name).that(fixture.events.events.single().security_mode_observed?.enc_alg).isEqualTo(alg)
            val finding = Replay.run(fixture).single()
            assertWithMessage(name).that(finding.signalClass).isEqualTo(SignalClass.STRONG)
            assertWithMessage(name).that(finding.incidentType).isEqualTo(IncidentType.ENCRYPTION_OFF)
        }
    }

    @Test
    fun `the modem cipher state with ciphering on gives nothing`() {
        assertThat(Replay.run("qmi_cipher_state_on")).isEmpty()
    }

    @Test
    fun `inside the attach window the finding carries the fired attach gate`() {
        assertThat(Replay.run("null_ciphering_in_attach_window").single().gateResult(GateId.ATTACH_WINDOW)?.fired)
            .isTrue()
    }

    @Test
    fun `without a security algorithm source the analyzer is not scheduled and shows its reason`() {
        val descriptor = checkUnavailableStates(Replay.compiled, DETECTOR)
        val analyzer = Replay.compiled
        val sources = descriptor.requires.any.map { it.value }
        assertThat(sources).isNotEmpty()

        // Any one source is enough.
        for (kept in sources) {
            val inputs = activationInputs(descriptor, (sources - kept).associateWith { AvailabilityStatus.UNAVAILABLE })
            assertWithMessage("only $kept").that(ActivationPlanner.evaluate(listOf(analyzer), inputs).activeIds)
                .containsExactly(descriptor.id)
        }

        // Tier 5: no source at all.
        val none = activationInputs(descriptor, sources.associateWith { AvailabilityStatus.UNAVAILABLE })
        val activation = ActivationPlanner.evaluate(listOf(analyzer), none).of(descriptor.id)
        assertThat(activation?.active).isFalse()
        for (id in sources) {
            assertThat(activation?.blockers).contains(Blocker(BlockReason.CAPABILITY_UNAVAILABLE, id))
        }

        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3, Tier.T4)
        assertThat(unavailableReasonKey(descriptor)).isEqualTo("null_cipher_unavailable_logs")
        assertThat(Replay.strings["null_cipher_unavailable_logs"]).isEqualTo("Unavailable on this phone")
    }

    private companion object {
        const val DETECTOR = "null_cipher"
    }
}
