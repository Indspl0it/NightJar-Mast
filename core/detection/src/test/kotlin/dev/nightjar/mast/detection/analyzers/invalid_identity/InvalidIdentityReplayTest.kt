package dev.nightjar.mast.detection.analyzers.invalid_identity

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.ReplayResult
import dev.nightjar.mast.detection.analyzers.support.checkUnavailableStates
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import dev.nightjar.mast.detection.analyzers.support.unavailableReasonKey
import org.junit.Test

/** Replays the invalid cell identity fixtures through the bundled descriptor and its Kotlin analyzer. */
class InvalidIdentityReplayTest {
    private val analyzer = BundledAnalyzers.compile(
        STEM,
        mapOf(InvalidIdentityAnalyzer.ID to InvalidIdentityAnalyzer { BundledAnalyzers.text(STEM) }),
    )

    private fun replay(name: String): ReplayResult = replayFixture(analyzer, DETECTOR, name)

    @Test
    fun `the test network on a SIM that is not a test SIM is a weak signal, reported once`() {
        val finding = replay("test_network_on_non_test_sim").findings.single()

        assertThat(finding.reason).isEqualTo("test_plmn")
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(analyzer.descriptor.gates).containsExactly(GateId.ROAMING_FOREIGN_PLMN)
    }

    @Test
    fun `an area code that the framework reports as unavailable gives nothing`() {
        replay("unavailable_area_code")
    }

    @Test
    fun `the test network on a test SIM gives nothing`() {
        replay("test_network_on_test_sim")
    }

    @Test
    fun `reserved area codes are weak signals and a valid NR area code is not`() {
        val result = replay("reserved_area_codes")

        assertThat(result.findings.map { it.signalClass }.toSet()).containsExactly(SignalClass.WEAK)
    }

    @Test
    fun `a country code outside the ITU list is a weak signal`() {
        replay("unknown_country_code")
    }

    @Test
    fun `cell IDs above the range of their network type are reported and the largest valid ones are not`() {
        replay("cell_id_checks")
    }

    @Test
    fun `neighbour cells are not checked`() {
        replay("neighbour_cells_are_not_checked")
    }

    @Test
    fun `every reason of the descriptor is weak`() {
        assertThat(analyzer.descriptor.signals.map { it.resolvedClass }.toSet()).containsExactly(SignalClass.WEAK)
        assertThat(analyzer.descriptor.signals.map { it.key })
            .containsExactlyElementsIn(InvalidReason.entries.map { it.key })
    }

    @Test
    fun `without cell information or the country data the analyzer is not scheduled and shows its reason`() {
        val descriptor = checkUnavailableStates(analyzer, DETECTOR)

        assertThat(unavailableReasonKey(descriptor)).isEqualTo("invalid_identity_unavailable_data")
        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5)
    }

    @Test
    fun `ordinary cells of every network type, with the largest valid values, give nothing`() {
        replay("normal_day_valid_cells")
    }

    @Test
    fun `assigned country codes on a roaming trip give nothing`() {
        replay("travel_roaming_assigned_country_codes")
    }

    @Test
    fun `a storm of handovers between valid cells gives nothing`() {
        replay("dense_city_handover_storm")
    }

    @Test
    fun `an invalid cell on the other SIM gives nothing on this SIM`() {
        replay("other_sim_invalid_cell")
    }

    @Test
    fun `an invalid cell with low confidence gives nothing`() {
        replay("low_confidence_invalid_cell")
    }

    @Test
    fun `a satellite cell is not range checked`() {
        replay("satellite_cell_is_not_range_checked")
    }

    private companion object {
        const val STEM = "invalid-identity"
        const val DETECTOR = "invalid_identity"
    }
}
