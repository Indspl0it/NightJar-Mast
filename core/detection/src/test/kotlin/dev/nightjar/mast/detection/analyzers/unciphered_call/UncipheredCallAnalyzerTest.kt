package dev.nightjar.mast.detection.analyzers.unciphered_call

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.detection.runtime.exec.simContext
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.CallStateChanged.Direction
import nightjar.contract.v1.CallStateChanged.State
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SecurityModeObserved
import okio.ByteString.Companion.toByteString
import org.junit.Test
import java.io.File

/** Unit tests of the unciphered call analyzer. Synthetic data only. */
class UncipheredCallAnalyzerTest {
    private val analyzer = UncipheredCallAnalyzer()
    private var seq = 0L

    private val gsmCtx: SimContext = simContext().copy(netType = NetType.NET_TYPE_GSM)
    private val nrCtx: SimContext = simContext().copy(netType = NetType.NET_TYPE_NR_SA)

    /** One event at second [atS]. */
    private fun base(atS: Long): NormalizedEvent {
        seq++
        return NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = atS * 1_000_000_000L,
            ts_wall_ms = 1_700_000_000_000L + atS * 1000L,
            sim = 0,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            backend = "qualcomm",
        )
    }

    private val hashA = IdHash(value_ = ByteArray(16) { 1 }.toByteString())
    private val hashB = IdHash(value_ = ByteArray(16) { 2 }.toByteString())

    private fun call(atS: Long, state: State, direction: Direction, hash: IdHash = hashA, emergency: Boolean = false, ims: Boolean = false) =
        base(atS).copy(
            call_state_changed = CallStateChanged(call_hash = hash, direction = direction, state = state, emergency = emergency, ims = ims),
        )

    /** A circuit-switched ciphering fact as the QMI source gives it. */
    private fun csOn(atS: Long, net: NetType = NetType.NET_TYPE_GSM) = base(atS).copy(
        security_mode_observed = SecurityModeObserved(
            layer = if (net == NetType.NET_TYPE_GSM) Layer.LAYER_GSM_RR else Layer.LAYER_AS,
            net_type = net,
            ciphering_on = true,
            cs_domain = true,
            accepted = true,
        ),
    )

    /** A packet-switched ciphering fact: never call ciphering. */
    private fun psOn(atS: Long) = base(atS).copy(
        security_mode_observed = SecurityModeObserved(
            layer = Layer.LAYER_GPRS_LLC,
            net_type = NetType.NET_TYPE_GSM,
            ciphering_on = true,
            accepted = true,
        ),
    )

    private fun netType(atS: Long, to: NetType) = base(atS).copy(
        net_type_changed = NetTypeChanged(from_net_type = NetType.NET_TYPE_NR_SA, to_net_type = to),
    )

    private fun run(events: List<Pair<NormalizedEvent, SimContext>>): List<Finding> {
        var state = analyzer.initialState()
        val findings = mutableListOf<Finding>()
        for ((event, ctx) in events) {
            val step = analyzer.onEvent(event, ctx, state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        return findings
    }

    private fun onGsm(vararg events: NormalizedEvent) = events.map { it to gsmCtx }

    @Test
    fun `an encrypted outgoing call gives nothing`() {
        val findings = run(onGsm(csOn(0), call(100, State.STATE_DIALING, Direction.DIRECTION_MO), csOn(102), call(140, State.STATE_DISCONNECTED, Direction.DIRECTION_MO)))
        assertThat(findings).isEmpty()
    }

    @Test
    fun `a connected outgoing call with no ciphering on a proven radio is strong`() {
        val findings = run(onGsm(csOn(0), call(100, State.STATE_DIALING, Direction.DIRECTION_MO), call(130, State.STATE_DISCONNECTED, Direction.DIRECTION_MO)))
        val finding = findings.single()
        assertThat(finding.analyzerId).isEqualTo(UncipheredCallAnalyzer.ID)
        assertThat(finding.reason).isEqualTo("unencrypted_call")
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.ENCRYPTION_OFF)
        assertThat(finding.evidenceSeqs).hasSize(2)
    }

    @Test
    fun `without proof the radio is never judged`() {
        val findings = run(onGsm(call(100, State.STATE_DIALING, Direction.DIRECTION_MO), call(130, State.STATE_DISCONNECTED, Direction.DIRECTION_MO)))
        assertThat(findings).isEmpty()
        // Packet ciphering is no proof of call ciphering.
        assertThat(run(onGsm(psOn(0), call(100, State.STATE_DIALING, Direction.DIRECTION_MO), call(130, State.STATE_DISCONNECTED, Direction.DIRECTION_MO)))).isEmpty()
    }

    @Test
    fun `a short outgoing call that never connected is not judged`() {
        val findings = run(onGsm(csOn(0), call(100, State.STATE_DIALING, Direction.DIRECTION_MO), call(105, State.STATE_DISCONNECTED, Direction.DIRECTION_MO)))
        assertThat(findings).isEmpty()
    }

    @Test
    fun `an incoming call ciphered before it rang gives nothing`() {
        val findings = run(onGsm(csOn(0), csOn(99), call(100, State.STATE_INCOMING, Direction.DIRECTION_MT), call(104, State.STATE_ACTIVE, Direction.DIRECTION_MT), call(160, State.STATE_DISCONNECTED, Direction.DIRECTION_MT)))
        assertThat(findings).isEmpty()
    }

    @Test
    fun `an answered incoming call with no ciphering is a finding, an unanswered one is not`() {
        val answered = run(onGsm(csOn(0), call(100, State.STATE_INCOMING, Direction.DIRECTION_MT), call(104, State.STATE_ACTIVE, Direction.DIRECTION_MT), call(106, State.STATE_DISCONNECTED, Direction.DIRECTION_MT)))
        assertThat(answered).hasSize(1)
        val missed = run(onGsm(csOn(0), call(100, State.STATE_INCOMING, Direction.DIRECTION_MT), call(130, State.STATE_DISCONNECTED, Direction.DIRECTION_MT)))
        assertThat(missed).isEmpty()
    }

    @Test
    fun `a call on 5G or IMS, or an emergency call, is never judged`() {
        val nr = listOf(csOn(0) to gsmCtx, call(100, State.STATE_DIALING, Direction.DIRECTION_MO) to nrCtx, call(140, State.STATE_DISCONNECTED, Direction.DIRECTION_MO) to nrCtx)
        assertThat(run(nr)).isEmpty()
        val ims = onGsm(csOn(0), call(100, State.STATE_DIALING, Direction.DIRECTION_MO, ims = true), call(140, State.STATE_DISCONNECTED, Direction.DIRECTION_MO))
        assertThat(run(ims)).isEmpty()
        val sos = onGsm(csOn(0), call(100, State.STATE_DIALING, Direction.DIRECTION_MO, emergency = true), call(140, State.STATE_DISCONNECTED, Direction.DIRECTION_MO))
        assertThat(run(sos)).isEmpty()
    }

    @Test
    fun `a fallback from 5G to GSM during the call is judged`() {
        val events = listOf(
            csOn(0) to gsmCtx,
            call(100, State.STATE_DIALING, Direction.DIRECTION_MO) to nrCtx,
            netType(101, NetType.NET_TYPE_GSM) to nrCtx,
            call(140, State.STATE_DISCONNECTED, Direction.DIRECTION_MO) to nrCtx,
        )
        assertThat(run(events)).hasSize(1)
    }

    @Test
    fun `a 3G call needs 3G proof`() {
        val umts = simContext().copy(netType = NetType.NET_TYPE_UMTS)
        val gsmProofOnly = listOf(csOn(0) to umts, call(100, State.STATE_DIALING, Direction.DIRECTION_MO) to umts, call(140, State.STATE_DISCONNECTED, Direction.DIRECTION_MO) to umts)
        assertThat(run(gsmProofOnly)).isEmpty()
        val proven = listOf(csOn(0, NetType.NET_TYPE_UMTS) to umts, call(100, State.STATE_DIALING, Direction.DIRECTION_MO) to umts, call(140, State.STATE_DISCONNECTED, Direction.DIRECTION_MO) to umts)
        assertThat(run(proven)).hasSize(1)
    }

    @Test
    fun `a stale ciphering fact long before the call does not cover it`() {
        val findings = run(onGsm(csOn(0), call(100, State.STATE_INCOMING, Direction.DIRECTION_MT), call(103, State.STATE_ACTIVE, Direction.DIRECTION_MT), call(150, State.STATE_DISCONNECTED, Direction.DIRECTION_MT)))
        assertThat(findings).hasSize(1)
    }

    @Test
    fun `a new call hash starts a new call and an unknown end is ignored`() {
        val events = onGsm(
            csOn(0),
            call(100, State.STATE_DIALING, Direction.DIRECTION_MO, hash = hashA),
            call(110, State.STATE_DIALING, Direction.DIRECTION_MO, hash = hashB),
            csOn(111),
            call(150, State.STATE_DISCONNECTED, Direction.DIRECTION_MO, hash = hashB),
            call(151, State.STATE_DISCONNECTED, Direction.DIRECTION_MO, hash = hashA),
        )
        assertThat(run(events)).isEmpty()
    }

    @Test
    fun `the state survives a round trip and bad bytes give an empty state`() {
        val state = UncipheredCallState(
            gsmProven = true,
            lastGsmOnNs = 5L,
            call = OpenCall(ByteArray(16) { 3 }, outgoing = true, startNs = 7L, firstSeq = 9L, onGsm = true, ciphered = true),
        )
        assertThat(UncipheredCallState.decode(state.encode())).isEqualTo(state)
        assertThat(UncipheredCallState.decode(byteArrayOf(9, 9))).isEqualTo(UncipheredCallState())
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
    }

    @Test
    fun `the descriptor copy matches the asset`() {
        val asset = File("src/main/assets/analyzers/unciphered-call.yaml").readText()
        assertThat(analyzer.descriptor).isEqualTo(AnalyzerDescriptorYaml.decode(asset))
        assertThat(analyzer.descriptor.kotlinClassName).isEqualTo(UncipheredCallAnalyzer::class.java.name)
        assertThat(analyzer.meta.requires).isEqualTo(analyzer.descriptor.requires.ids)
    }
}
