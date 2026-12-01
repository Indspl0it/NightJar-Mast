package dev.nightjar.mast.detection.analyzers.smc_without_aka

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.ReplayResult
import dev.nightjar.mast.detection.analyzers.support.ReplayWorld
import dev.nightjar.mast.detection.analyzers.support.checkUnavailableStates
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import dev.nightjar.mast.detection.analyzers.support.unavailableReasonKey
import org.junit.Test

/**
 * Replays the security mode fixtures through the bundled descriptor. The analyzer keys on the
 * modem's own verdict line after each security mode command (the AKA check); the command line
 * alone carries no verdict and stays unknown.
 */
class SmcWithoutAkaReplayTest {
    private val analyzer = BundledAnalyzers.compile(STEM)

    private fun replay(name: String, world: ReplayWorld = ReplayWorld()): ReplayResult =
        replayFixture(analyzer, DETECTOR, name, world)

    @Test
    fun `a security mode command after an authentication gives nothing`() {
        replay("security_mode_after_authentication")
    }

    @Test
    fun `a security mode command that reuses a stored key set gives nothing`() {
        replay("stored_key_set_reused")
    }

    @Test
    fun `a security mode command with no authentication is strong proof`() {
        val finding = replay("security_mode_without_authentication_refused").findings.single()

        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.ENCRYPTION_OFF)
        assertThat(analyzer.descriptor.gates).containsExactly(GateId.ATTACH_WINDOW)
    }

    @Test
    fun `an LTE security mode accepted without authentication is strong proof`() {
        val finding = replay("lte_security_mode_accepted_without_authentication").findings.single()

        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
    }

    @Test
    fun `a completed authentication gives nothing`() {
        replay("authentication_completed")
    }

    @Test
    fun `a radio layer security line is not checked`() {
        replay("radio_layer_line_is_not_checked")
    }

    @Test
    fun `during an emergency call the analyzer is quiet`() {
        val world = ReplayWorld()
        val result = replay("security_mode_without_authentication_in_emergency_call", world)

        assertThat(analyzer.descriptor.quietDuringEmergencyCall).isTrue()
        assertThat(result.findings).isEmpty()
        assertThat(result.stats.droppedEmissions).isEqualTo(1)
    }

    @Test
    fun `a security mode line below the minimum confidence gives nothing`() {
        assertThat(replay("low_confidence_security_mode").stats.belowConfidence).isEqualTo(1)
    }

    @Test
    fun `without the security procedure logs the analyzer is not scheduled and shows its reason`() {
        val descriptor = checkUnavailableStates(analyzer, DETECTOR)

        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3)
        assertThat(unavailableReasonKey(descriptor)).isEqualTo("smc_without_aka_unavailable_data")
    }

    private companion object {
        const val STEM = "smc-without-aka"
        const val DETECTOR = "smc_without_aka"
    }
}
