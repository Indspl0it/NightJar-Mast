package dev.nightjar.mast.detection.analyzers.nitz_jump

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.ReplayResult
import dev.nightjar.mast.detection.analyzers.support.checkUnavailableStates
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import dev.nightjar.mast.detection.analyzers.support.unavailableReasonKey
import org.junit.Test

/** Replays the network time fixtures through the bundled descriptor. */
class NitzJumpReplayTest {
    private val analyzer = BundledAnalyzers.compile(STEM)

    private fun replay(name: String): ReplayResult = replayFixture(analyzer, DETECTOR, name)

    @Test
    fun `time updates with an unchanged offset and a small difference give nothing`() {
        replay("nitz_update_with_unchanged_offset")
    }

    @Test
    fun `a network time more than two minutes from the local clock is a weak signal`() {
        val result = replay("network_time_jump")

        assertThat(result.findings.map { it.signalClass }.toSet()).containsExactly(SignalClass.WEAK)
        assertThat(result.findings.map { it.incidentType }.toSet()).containsExactly(IncidentType.UNTRUSTED_TOWER)
        assertThat(analyzer.descriptor.gates).containsExactly(GateId.ROAMING_FOREIGN_PLMN, GateId.ATTACH_WINDOW)
    }

    /**
     * Known limit, written down so that it shows when it changes: the time update event carries only
     * the new offset, and the guard context has no previous offset and no travel state. So an offset
     * change from +05:30 to +08:00 with the same network time gives no finding yet. The time zone
     * reason waits for a contract change; this test then needs the finding.
     */
    @Test
    fun `an offset change with the same network time is not seen until the event carries the previous offset`() {
        replay("offset_change_without_time_jump")
    }

    @Test
    fun `a difference of exactly two minutes gives nothing and one millisecond more gives a finding`() {
        replay("time_difference_at_the_limit")
    }

    @Test
    fun `a time update below the minimum confidence gives nothing`() {
        assertThat(replay("low_confidence_time_update").stats.belowConfidence).isEqualTo(1)
    }

    @Test
    fun `without network time the analyzer is not scheduled and shows its reason`() {
        val descriptor = checkUnavailableStates(analyzer, DETECTOR)

        assertThat(unavailableReasonKey(descriptor)).isEqualTo("nitz_jump_unavailable_data")
    }

    private companion object {
        const val STEM = "nitz-jump"
        const val DETECTOR = "nitz_jump"
    }
}
