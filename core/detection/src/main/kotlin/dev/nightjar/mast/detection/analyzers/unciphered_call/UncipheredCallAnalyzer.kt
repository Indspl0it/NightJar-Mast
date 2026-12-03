package dev.nightjar.mast.detection.analyzers.unciphered_call

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SecurityModeObserved
import javax.inject.Inject

/**
 * Finds a 2G or 3G call that ran without ciphering.
 *
 * In 2G and 3G the network starts the ciphering of a call connection before the call set-up. A
 * modem that reports circuit-switched ciphering (a `SecurityModeObserved` with ciphering on for
 * the circuit-switched domain) shows it for every encrypted call, also for one that nobody
 * answers. A circuit-switched domain without ciphering while idle is normal, so the absence of
 * ciphering is judged only for a call, when the call ends:
 *
 * - The call ran on GSM or UMTS (the network type of the SIM, a network type change or a
 *   ciphering fact of that radio during the call).
 * - The source has shown before on this SIM that it reports call ciphering for that radio
 *   ("proven"). Until then the radio is not judged, so a source without the field never gives a
 *   finding.
 * - The call counts as connected: an incoming call that reached the active state, or an outgoing
 *   call of at least [MIN_OUTGOING_NS] (the framework gives no active state for outgoing calls).
 *   The length is the gap between two event times, never a timer.
 * - No circuit-switched ciphering fact came during the call or in the [PRE_CALL_NS] before its
 *   first event (an incoming call is ciphered before it rings).
 * - The call is neither an emergency call nor an IMS call.
 *
 * Unknown context never gives a finding.
 */
class UncipheredCallAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(CapabilityId("obs.gsm.cipher_state")),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(UncipheredCallDescriptor.YAML) }

    override fun initialState(): ByteArray = UncipheredCallState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val old = UncipheredCallState.decode(state)
        event.call_state_changed?.let { return onCall(old, it, event, ctx) }
        event.security_mode_observed?.let { return AnalyzerStep(onCipher(old, it, event).encode()) }
        event.net_type_changed?.let { return AnalyzerStep(onNetType(old, it).encode()) }
        return AnalyzerStep.unchanged(state)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** No time-based work: only an event changes the state. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun onCipher(old: UncipheredCallState, mode: SecurityModeObserved, event: NormalizedEvent): UncipheredCallState {
        val gsm = mode.net_type == NetType.NET_TYPE_GSM
        val umts = mode.net_type == NetType.NET_TYPE_UMTS
        if (!gsm && !umts) return old
        val callCiphered = mode.ciphering_on == true && mode.layer != Layer.LAYER_GPRS_LLC &&
            (mode.cs_domain || mode.layer == Layer.LAYER_GSM_RR)
        val at = event.ts_elapsed_ns
        var next = old
        if (callCiphered) {
            next = if (gsm) next.copy(gsmProven = true, lastGsmOnNs = at) else next.copy(umtsProven = true, lastUmtsOnNs = at)
        }
        val call = next.call ?: return next
        return next.copy(
            call = call.copy(
                onGsm = call.onGsm || gsm,
                onUmts = call.onUmts || umts,
                ciphered = call.ciphered || callCiphered,
            ),
        )
    }

    private fun onNetType(old: UncipheredCallState, change: NetTypeChanged): UncipheredCallState {
        val call = old.call ?: return old
        return old.copy(
            call = call.copy(
                onGsm = call.onGsm || change.to_net_type == NetType.NET_TYPE_GSM,
                onUmts = call.onUmts || change.to_net_type == NetType.NET_TYPE_UMTS,
            ),
        )
    }

    private fun onCall(old: UncipheredCallState, change: CallStateChanged, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        val hash = change.call_hash?.value_?.toByteArray() ?: ByteArray(0)
        val at = event.ts_elapsed_ns
        // A call event without a hash belongs to the open call; one with another hash starts a new call.
        val current = old.call?.takeIf { it.hash.contentEquals(hash) || hash.isEmpty() }
        if (change.state == CallStateChanged.State.STATE_DISCONNECTED) {
            // The end of a call that this SIM never saw start: nothing to judge.
            val call = current ?: return AnalyzerStep(old.encode())
            val ended = withContext(call, change, ctx)
            val finding = judge(old, ended, event, ctx)
            return AnalyzerStep(old.copy(call = null).encode(), listOfNotNull(finding))
        }
        val base = current ?: OpenCall(
            hash = hash,
            outgoing = change.direction == CallStateChanged.Direction.DIRECTION_MO ||
                change.state == CallStateChanged.State.STATE_DIALING,
            startNs = at,
            firstSeq = event.seq,
            ciphered = cipheredBefore(old, at),
        )
        val updated = withContext(base, change, ctx).let {
            if (change.state == CallStateChanged.State.STATE_ACTIVE) it.copy(connected = true) else it
        }
        return AnalyzerStep(old.copy(call = updated).encode())
    }

    /** True when a call ciphering fact came within [PRE_CALL_NS] before [startNs]. */
    private fun cipheredBefore(old: UncipheredCallState, startNs: Long): Boolean =
        listOfNotNull(old.lastGsmOnNs, old.lastUmtsOnNs).any { it <= startNs && startNs - it <= PRE_CALL_NS }

    private fun withContext(call: OpenCall, change: CallStateChanged, ctx: SimContext): OpenCall = call.copy(
        onGsm = call.onGsm || ctx.netType == NetType.NET_TYPE_GSM,
        onUmts = call.onUmts || ctx.netType == NetType.NET_TYPE_UMTS,
        emergency = call.emergency || change.emergency,
        ims = call.ims || change.ims,
    )

    private fun judge(old: UncipheredCallState, call: OpenCall, event: NormalizedEvent, ctx: SimContext): Finding? {
        if (call.emergency || call.ims || call.ciphered) return null
        val judged = (call.onGsm && old.gsmProven) || (call.onUmts && old.umtsProven)
        if (!judged) return null
        val lengthNs = event.ts_elapsed_ns - call.startNs
        val connected = call.connected || (call.outgoing && lengthNs >= MIN_OUTGOING_NS)
        if (!connected) return null
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.HIGH,
            signalClass = SignalClass.STRONG,
            incidentType = IncidentType.ENCRYPTION_OFF,
            reason = REASON,
            signalKey = "$ID.$REASON",
            phenomenon = PHENOMENON,
            tags = emptyList(),
            clusterKey = Finding.NO_CLUSTER,
            evidenceSeqs = listOf(call.firstSeq, event.seq).distinct(),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            cellKey = ctx.cellKey,
            tsElapsedNs = event.ts_elapsed_ns,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
            formatArgs = emptyList(),
        )
    }

    companion object {
        const val ID: String = "unciphered_call"
        const val VERSION: Int = 1
        const val REASON: String = "unencrypted_call"
        const val PHENOMENON: String = "unciphered_call.call_without_ciphering"

        /** The shortest outgoing call that counts as connected: 10 s from dialling to the end. */
        const val MIN_OUTGOING_NS: Long = 10_000_000_000L

        /** How long before the first call event a ciphering fact still belongs to the call. */
        const val PRE_CALL_NS: Long = 15_000_000_000L
    }
}
