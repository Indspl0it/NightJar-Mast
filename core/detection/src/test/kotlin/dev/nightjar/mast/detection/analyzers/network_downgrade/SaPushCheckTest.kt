package dev.nightjar.mast.detection.analyzers.network_downgrade

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SimChanged
import nightjar.contract.v1.Source
import nightjar.contract.v1.SuciProvisioning
import org.junit.Test

/**
 * The 5G standalone check of the network type drop detector (reason `sa_pushed_to_nsa`, moved here
 * from the SIM ID hiding detector). Synthetic events only.
 */
class SaPushCheckTest {
    private val analyzer = NetworkDowngradeAnalyzer()
    private val ev = Events(seq = 10_000L)
    private var seq = 0L

    private fun base(atNs: Long, sim: Int) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atNs,
        sim = sim,
        source = Source.SOURCE_QMI,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "test",
        ts_wall_ms = BASE_WALL_MS + atNs / 1_000_000L,
    )

    private fun suci(atNs: Long, saCapable: Boolean = true, sim: Int = 0) = base(atNs, sim).copy(
        suci_provisioning = SuciProvisioning(
            scheme_id = 1,
            hn_key_present = true,
            hn_key_id = 1,
            calc_on = SuciProvisioning.CalcOn.CALC_ON_USIM,
            sa_capable = saCapable,
        ),
    )

    private fun simChanged(atNs: Long, sim: Int = 0) = base(atNs, sim).copy(sim_changed = SimChanged(change = SimChanged.Change.CHANGE_INSERTED))

    private val moveAt = BASE_NS + 300 * SECOND_NS

    /** A capable SIM on good NR standalone for two minutes before [moveAt]. */
    private fun onGoodSa(lane: Lane, sim: Int = 0, rsrp: Int = -80, saCapable: Boolean = true) {
        lane.feed(suci(moveAt - 140 * SECOND_NS, saCapable = saCapable, sim = sim))
        var at = moveAt - 130 * SECOND_NS
        while (at < moveAt) {
            lane.feed(ev.cell(at, NetType.NET_TYPE_NR_SA, rsrp, sim = sim))
            at += 10 * SECOND_NS
        }
    }

    @Test
    fun `SIM 1 on good NR standalone moved to LTE with no own change is a medium finding`() {
        val lane = Lane(analyzer, sim = 1)
        onGoodSa(lane, sim = 1)
        val move = ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE, sim = 1)
        val finding = lane.feed(move).single()
        assertThat(finding.analyzerId).isEqualTo(NetworkDowngradeAnalyzer.ID)
        assertThat(finding.reason).isEqualTo(NetworkDowngradeAnalyzer.REASON_SA_PUSHED)
        assertThat(finding.reason).isEqualTo("sa_pushed_to_nsa")
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_ID_REQUESTED)
        assertThat(finding.evidenceSeqs.last()).isEqualTo(move.seq)
        assertThat(finding.phenomenon).isEqualTo("suci.sa_pushed_to_nsa")
        assertThat(finding.tags).doesNotContain("downgrade")
    }

    @Test
    fun `a move to LTE while a call is active gives no finding`() {
        // EPS fallback: a voice call on a phone with no voice over 5G moves the SIM to LTE.
        val ordinary = Lane(analyzer, callActive = true)
        onGoodSa(ordinary)
        assertThat(ordinary.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE))).isEmpty()

        val emergency = Lane(analyzer, emergencyCall = true)
        onGoodSa(emergency)
        assertThat(emergency.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE))).isEmpty()

        // The call context comes from the call-state events: an emergency call that is dialling.
        val dialled = Lane(analyzer)
        onGoodSa(dialled)
        dialled.feed(ev.call(moveAt - SECOND_NS, CallStateChanged.State.STATE_DIALING, emergency = true))
        assertThat(dialled.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE))).isEmpty()
    }

    @Test
    fun `a move to LTE after the call ended is judged as usual`() {
        val lane = Lane(analyzer, callActive = true)
        onGoodSa(lane)
        lane.callActive = false
        assertThat(lane.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE))).hasSize(1)
    }

    @Test
    fun `the quiet-during-call rule is on this reason only, as a per-reason entry`() {
        val descriptor = analyzer.descriptor
        assertThat(descriptor.quietDuringCallFor(NetworkDowngradeAnalyzer.REASON_SA_PUSHED)).isTrue()
        assertThat(descriptor.quietDuringEmergencyCallFor(NetworkDowngradeAnalyzer.REASON_SA_PUSHED)).isTrue()
        for (reason in listOf(
            NetworkDowngradeAnalyzer.REASON_2G,
            NetworkDowngradeAnalyzer.REASON_3G,
            NetworkDowngradeAnalyzer.REASON_NOT_LEARNED,
            NetworkDowngradeAnalyzer.REASON_PARTNER_ROAMING,
        )) {
            assertWithMessage(reason).that(descriptor.quietDuringCallFor(reason)).isFalse()
        }
        // The same in the shipped asset, which the app runs.
        val asset = assetDescriptor("network-downgrade")
        assertThat(asset.quietDuringCallFor(NetworkDowngradeAnalyzer.REASON_SA_PUSHED)).isTrue()
        assertThat(asset.quietDuringCallFor(NetworkDowngradeAnalyzer.REASON_2G)).isFalse()
    }

    @Test
    fun `the reason has its own gates, never the 2G gate or the second SIM witness`() {
        val asset = assetDescriptor("network-downgrade")
        assertThat(asset.gatesFor(NetworkDowngradeAnalyzer.REASON_SA_PUSHED))
            .containsExactly(GateId.COVERAGE_HOLE, GateId.ROAMING_FOREIGN_PLMN)
        val strings = asset.reasonStrings.getValue(NetworkDowngradeAnalyzer.REASON_SA_PUSHED)
        assertThat(strings.title.key).isEqualTo("network_downgrade_sa_push_title")
    }

    @Test
    fun `a move to 5G non-standalone counts too, and one move gives one finding`() {
        val lane = Lane(analyzer)
        onGoodSa(lane)
        assertThat(lane.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA))).hasSize(1)
        assertThat(lane.feed(ev.registration(moveAt + SECOND_NS, RegistrationState.State.STATE_REGISTERED_HOME, NetType.NET_TYPE_LTE))).isEmpty()
        // Back on standalone, a new move reports again.
        val second = moveAt + 600 * SECOND_NS
        lane.feed(ev.netType(second - 200 * SECOND_NS, NetType.NET_TYPE_LTE, NetType.NET_TYPE_NR_SA))
        var at = second - 50 * SECOND_NS
        while (at < second) {
            lane.feed(ev.cell(at, NetType.NET_TYPE_NR_SA, -85))
            at += 10 * SECOND_NS
        }
        assertThat(lane.feed(ev.netType(second, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE))).hasSize(1)
    }

    @Test
    fun `a change by NightJar or by the user gives nothing`() {
        for (reason in listOf(NetTypeChanged.Reason.REASON_USER_POLICY, NetTypeChanged.Reason.REASON_NIGHTJAR_ACTION)) {
            val lane = Lane(analyzer)
            onGoodSa(lane)
            assertWithMessage("$reason").that(lane.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE, reason))).isEmpty()
        }
        val journalled = Lane(analyzer)
        onGoodSa(journalled)
        journalled.feed(ev.enforcement(moveAt - 30 * SECOND_NS, 4L, EnforcementEvent.Phase.PHASE_COMMITTED))
        assertThat(journalled.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE))).isEmpty()
    }

    @Test
    fun `poor RSRP gives nothing, so a coverage loss on both SIMs never reports`() {
        for (sim in 0..1) {
            val lane = Lane(analyzer, sim)
            onGoodSa(lane, sim = sim, rsrp = -106)
            assertThat(lane.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE, sim = sim))).isEmpty()
        }
        // -105 dBm is still good.
        val edge = Lane(analyzer)
        onGoodSa(edge, rsrp = NetworkDowngradeAnalyzer.SA_MIN_RSRP_DBM)
        assertThat(edge.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE))).hasSize(1)
    }

    @Test
    fun `unknown inputs give nothing`() {
        // Standalone capability false means not known.
        val notCapable = Lane(analyzer)
        onGoodSa(notCapable, saCapable = false)
        assertThat(notCapable.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE))).isEmpty()

        // No SIM profile at all.
        val noProfile = Lane(analyzer)
        var at = moveAt - 130 * SECOND_NS
        while (at < moveAt) {
            noProfile.feed(ev.cell(at, NetType.NET_TYPE_NR_SA, -80))
            at += 10 * SECOND_NS
        }
        assertThat(noProfile.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE))).isEmpty()

        // A trigger below medium confidence.
        val low = Lane(analyzer)
        onGoodSa(low)
        assertThat(low.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE, confidence = Confidence.CONFIDENCE_LOW))).isEmpty()

        // Watched for less than two minutes.
        val young = Lane(analyzer)
        young.feed(suci(moveAt - 50 * SECOND_NS))
        young.feed(ev.cell(moveAt - 40 * SECOND_NS, NetType.NET_TYPE_NR_SA, -80), ev.cell(moveAt - 10 * SECOND_NS, NetType.NET_TYPE_NR_SA, -80))
        assertThat(young.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE))).isEmpty()

        // A loss of service, and the no-service reason.
        val lost = Lane(analyzer)
        onGoodSa(lost)
        lost.feed(ev.registration(moveAt - SECOND_NS, RegistrationState.State.STATE_NO_SERVICE, NetType.NET_TYPE_UNSPECIFIED))
        assertThat(lost.feed(ev.netType(moveAt, NetType.NET_TYPE_UNSPECIFIED, NetType.NET_TYPE_LTE))).isEmpty()
        val noService = Lane(analyzer)
        onGoodSa(noService)
        assertThat(noService.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE, NetTypeChanged.Reason.REASON_NO_SERVICE))).isEmpty()

        // A device-wide move.
        val device = Lane(analyzer)
        onGoodSa(device)
        assertThat(device.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE, sim = -1))).isEmpty()
    }

    @Test
    fun `a SIM change starts a new SIM load`() {
        val lane = Lane(analyzer)
        onGoodSa(lane)
        // The new SIM has not said that it can use 5G standalone.
        lane.feed(simChanged(moveAt - 5 * SECOND_NS))
        assertThat(lane.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_LTE))).isEmpty()
        val state = NetworkDowngradeState.decode(lane.stateBytes())
        assertThat(state.saCapable).isEqualTo(NetworkDowngradeState.UNKNOWN)
    }

    @Test
    fun `the 5G standalone view survives a checkpoint and ticks drop old samples`() {
        val lane = Lane(analyzer)
        onGoodSa(lane)
        val bytes = lane.stateBytes()
        val restored = NetworkDowngradeState.decode(bytes)
        assertThat(restored.encode()).isEqualTo(bytes)
        assertThat(restored.saCapable).isEqualTo(NetworkDowngradeState.CAPABLE)
        assertThat(restored.onStandalone).isTrue()
        assertThat(restored.saSamples).isNotEmpty()
        assertThat(analyzer.nextDeadlineNs(bytes, moveAt)).isNull()
        lane.tick(moveAt + 600 * SECOND_NS)
        assertThat(NetworkDowngradeState.decode(lane.stateBytes()).saSamples).isEmpty()
    }
}
