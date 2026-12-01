package dev.nightjar.mast.detection.analyzers.sib_legacy_priority

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.ReplayResult
import dev.nightjar.mast.detection.analyzers.support.activationInputs
import dev.nightjar.mast.detection.analyzers.support.checkUnavailableStates
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import dev.nightjar.mast.detection.analyzers.support.unavailableReasonKey
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.Blocker
import org.junit.Test

/** Replays the 2G broadcast priority fixtures through the bundled descriptor. */
class SibLegacyPriorityReplayTest {
    private val analyzer = BundledAnalyzers.compile(STEM)

    private fun replay(name: String): ReplayResult = replayFixture(analyzer, DETECTOR, name)

    @Test
    fun `a GERAN priority above every LTE priority of the cell is a medium signal`() {
        val finding = replay("sib7_geran_priority_above_lte").findings.single()

        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.FORCED_2G)
        assertThat(analyzer.descriptor.gates).contains(GateId.TWO_G_NORMAL_HERE)
    }

    @Test
    fun `a cell whose SIB5 has no LTE priority gives no finding`() {
        replay("sib5_without_lte_priority")
    }

    @Test
    fun `a UTRA priority above every LTE priority is a medium signal`() {
        assertThat(replay("utra_priority_above_lte").findings.single().signalClass).isEqualTo(SignalClass.MEDIUM)
    }

    @Test
    fun `equal or lower legacy priorities give no finding`() {
        replay("equal_or_lower_legacy_priority")
    }

    @Test
    fun `system information below the minimum confidence gives no finding`() {
        assertThat(replay("low_confidence_system_information").stats.belowConfidence).isEqualTo(1)
    }

    @Test
    fun `the analyzer never makes a strong signal`() {
        assertThat(analyzer.descriptor.signals.map { it.resolvedClass }).doesNotContain(SignalClass.STRONG)
    }

    @Test
    fun `on a phone without decoded system information the row shows the over-the-air reason`() {
        val descriptor = checkUnavailableStates(analyzer, DETECTOR)

        // Only the over-the-air tier decodes system information: modem logs (T1) do not.
        assertThat(descriptor.tiers).containsExactly(Tier.T2)
        val noSib = activationInputs(descriptor, mapOf(SIB_CONTENT to AvailabilityStatus.UNAVAILABLE))
        val activation = ActivationPlanner.evaluate(listOf(analyzer), noSib).of(descriptor.id)
        assertThat(activation?.blockers).contains(Blocker(BlockReason.CAPABILITY_UNAVAILABLE, SIB_CONTENT))
        assertThat(unavailableReasonKey(descriptor)).isEqualTo("sib_legacy_priority_unavailable_ota")
    }

    private companion object {
        const val STEM = "sib-legacy-priority"
        const val DETECTOR = "sib_legacy_priority"
        const val SIB_CONTENT = "obs.sib.content"
    }
}
