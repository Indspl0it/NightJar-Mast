package dev.nightjar.mast.detection.analyzers.presecurity_redirect

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.NS_PER_SECOND
import dev.nightjar.mast.detection.analyzers.support.REPLAY_SIM
import dev.nightjar.mast.detection.analyzers.support.ReplayResult
import dev.nightjar.mast.detection.analyzers.support.ReplayWorld
import dev.nightjar.mast.detection.analyzers.support.checkUnavailableStates
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import dev.nightjar.mast.detection.analyzers.support.unavailableReasonKey
import dev.nightjar.mast.detection.dsl.GuardContext
import org.junit.Test

/**
 * Replays the pre-security redirect fixtures through the bundled descriptor.
 *
 * The context gates and the verdict step they cause belong to the verdict engine. These tests show
 * that the analyzer reports the finding with its class whatever the context, that the descriptor
 * lists the gate, and that the context the gate reads has the expected value.
 */
class PresecurityRedirectReplayTest {
    private val analyzer = BundledAnalyzers.compile(STEM)

    private fun replay(name: String, world: ReplayWorld = ReplayWorld(), endNs: Long? = null): ReplayResult =
        replayFixture(analyzer, DETECTOR, name, world, endNs)

    private fun ReplayWorld.gateContext(): GuardContext = guardContext(null, REPLAY_SIM, simContext)

    @Test
    fun `an NR release without a redirect target emits nothing`() {
        replay("nr_release_without_redirect", endNs = END_NS)
    }

    @Test
    fun `a call fallback after security and the redirect back from 2G to LTE emit nothing`() {
        replay("csfb_then_redirect_back_to_lte", endNs = END_NS)
    }

    @Test
    fun `a release to 2G before security is strong proof and the 2G gate stays off where 2G is not learned`() {
        val world = ReplayWorld()
        val result = replay("ota_release_to_geran_before_security", world)

        val finding = result.findings.single()
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.FORCED_2G)
        assertThat(analyzer.descriptor.gates).contains(GateId.TWO_G_NORMAL_HERE)
        assertThat(world.gateContext().twoGNormalHere()).isFalse()
    }

    @Test
    fun `where 2G is normal the class stays strong and the 2G gate input is true`() {
        val world = ReplayWorld()
        val result = replay("ota_release_to_geran_where_2g_is_normal", world)

        assertThat(result.findings.single().signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(analyzer.descriptor.gates).contains(GateId.TWO_G_NORMAL_HERE)
        assertThat(world.gateContext().twoGNormalHere()).isTrue()
    }

    @Test
    fun `during an emergency call the analyzer is quiet`() {
        val world = ReplayWorld()
        val result = replay("ota_release_to_geran_in_emergency_call", world)

        assertThat(analyzer.descriptor.quietDuringEmergencyCall).isTrue()
        assertThat(result.findings).isEmpty()
        assertThat(result.stats.droppedEmissions).isEqualTo(1)
    }

    @Test
    fun `a release to 3G before security is strong proof`() {
        val finding = replay("release_to_utra_before_security").findings.single()

        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.FORCED_2G)
    }

    @Test
    fun `a 2G priority before security is a medium signal and later security makes no more findings`() {
        val finding = replay("priority_to_geran_before_security").findings.single()

        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
    }

    @Test
    fun `a refused security mode never secures the connection`() {
        replay("refused_security_never_secures")
    }

    @Test
    fun `a release with no connection start seen emits nothing`() {
        replay("release_without_connection_start")
    }

    @Test
    fun `a release after the security line was lost emits nothing`() {
        replay("release_after_lost_security_line")
    }

    @Test
    fun `network type changes by the user or by NightJar emit nothing`() {
        replay("own_network_type_changes")
    }

    @Test
    fun `a redirect below the minimum confidence emits nothing`() {
        val result = replay("low_confidence_redirect")

        assertThat(result.stats.belowConfidence).isEqualTo(1)
    }

    @Test
    fun `a redirect to NR or LTE is not a downgrade`() {
        replay("redirect_to_nr_is_not_a_downgrade")
    }

    @Test
    fun `a 2G start by redirect with no release line is corroboration only`() {
        val finding = replay("moved_to_2g_without_release_line").findings.single()

        assertThat(finding.signalClass).isEqualTo(SignalClass.CORROBORATION)
    }

    @Test
    fun `two replays of the same events give the same findings`() {
        val first = replay("refused_security_never_secures")
        val second = replay("refused_security_never_secures")

        assertThat(second.findings).isEqualTo(first.findings)
    }

    @Test
    fun `without its modem log capabilities the analyzer is not scheduled and shows its reason`() {
        val descriptor = checkUnavailableStates(analyzer, DETECTOR)

        assertThat(unavailableReasonKey(descriptor)).isEqualTo("presecurity_redirect_unavailable_no_modem_logs")
        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3)
    }

    private companion object {
        const val STEM = "presecurity-redirect"
        const val DETECTOR = "presecurity_redirect"
        const val END_NS = 1_100L * NS_PER_SECOND
    }
}
