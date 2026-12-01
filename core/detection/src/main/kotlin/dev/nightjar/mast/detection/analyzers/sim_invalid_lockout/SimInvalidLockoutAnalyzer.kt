package dev.nightjar.mast.detection.analyzers.sim_invalid_lockout

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import javax.inject.Inject
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank

/**
 * Finds a SIM that the network locks out: a reject without integrity protection, then within 60
 * seconds a denied, limited or emergency-only state, while the serving cell signal is good.
 *
 * - [REASON_SIM_INVALID]: the reject cause marks the SIM as not valid (3, 6, 7, 8). Raw HIGH,
 *   class MEDIUM.
 * - [REASON_DENIED]: another cause, or a reject whose protection is not known. Raw LOW, class WEAK.
 * - [REASON_NOT_SEEN]: the state with good signal, but this SIM never got a reject event, so the
 *   modem reject source is missing (firmware-only phones). Raw INFO, information only.
 * - No finding: a protected reject; no service or searching; a SIM change, a radio power change
 *   or a NightJar action in the 60 seconds before the state; no RSRP in those 60 seconds or an
 *   RSRP below -100 dBm; an unspecified state; an event for the whole device instead of a SIM.
 * - One finding per lockout: the next one needs a registration or a SIM change first.
 * - Findings below medium confidence are not made.
 */
class SimInvalidLockoutAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(
            CapabilityId("obs.reg.state"),
            CapabilityId("obs.cell.signal"),
            CapabilityId("ctx.journal"),
        ),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(SimInvalidLockoutDescriptor.YAML) }

    override fun initialState(): ByteArray = SimInvalidLockoutState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val old = SimInvalidLockoutState.decode(state)
        val now = event.ts_elapsed_ns
        val reject = event.reject_received
        val registration = event.registration_state
        val cell = event.cell_observed
        return when {
            event.sim_changed != null -> AnalyzerStep(old.copy(exclusionNs = now, reject = null, lockedOut = false).encode())
            event.radio_power_changed != null || event.enforcement_event != null ->
                AnalyzerStep(old.copy(exclusionNs = now, reject = null).encode())
            reject != null -> AnalyzerStep(onReject(old, reject, event).encode())
            // A serving cell without a valid RSRP (for example GSM) drops the older sample.
            cell != null && cell.serving -> {
                val sample = if (cell.rsrp in VALID_RSRP_DBM) Seen(event.seq, now, rank(event.confidence), cell.rsrp) else null
                AnalyzerStep(old.copy(rsrp = sample).encode())
            }
            registration != null -> onRegistration(old, registration, event, ctx)
            else -> AnalyzerStep.unchanged(state)
        }
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** A tick does no work for this analyzer, so only an event can change the state. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun onReject(old: SimInvalidLockoutState, reject: RejectReceived, event: NormalizedEvent): SimInvalidLockoutState {
        val seen = old.copy(rejectSeen = true)
        val cause = when (protectionOf(reject)) {
            true -> return seen.copy(reject = null)
            false -> reject.cause.toInt()
            null -> UNKNOWN_PROTECTION
        }
        return seen.copy(reject = Seen(event.seq, event.ts_elapsed_ns, rank(event.confidence), cause))
    }

    private fun onRegistration(
        old: SimInvalidLockoutState,
        registration: RegistrationState,
        event: NormalizedEvent,
        ctx: SimContext,
    ): AnalyzerStep {
        val now = event.ts_elapsed_ns
        when (registration.state) {
            RegistrationState.State.STATE_REGISTERED_HOME,
            RegistrationState.State.STATE_REGISTERED_ROAMING,
            -> return AnalyzerStep(old.copy(lockedOut = false, reject = null).encode())
            RegistrationState.State.STATE_DENIED,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            -> Unit
            else -> return AnalyzerStep(old.encode())
        }
        if (old.lockedOut || event.sim < 0) return AnalyzerStep(old.encode())
        if (old.exclusionNs != null && (now - old.exclusionNs) in 0..WINDOW_NS) return AnalyzerStep(old.encode())
        val rsrp = old.rsrp?.takeIf { (now - it.atNs) in 0..WINDOW_NS && it.value >= MIN_RSRP_DBM }
            ?: return AnalyzerStep(old.encode())
        val reject = old.reject?.takeIf { (now - it.atNs) in 0..WINDOW_NS }
        val reason = when {
            reject == null && !old.rejectSeen -> REASON_NOT_SEEN
            reject == null -> return AnalyzerStep(old.encode())
            reject.value in SIM_INVALID_CAUSES -> REASON_SIM_INVALID
            else -> REASON_DENIED
        }
        val evidence = listOfNotNull(reject, rsrp).map { it.seq } + event.seq
        val confidence = (listOfNotNull(reject, rsrp).map { it.confidence } + rank(event.confidence)).min()
        val next = old.copy(lockedOut = true, reject = null)
        if (confidence < rank(Confidence.CONFIDENCE_MEDIUM)) return AnalyzerStep(next.encode())
        val finding = Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = when (reason) {
                REASON_SIM_INVALID -> RawSeverity.HIGH
                REASON_DENIED -> RawSeverity.LOW
                else -> RawSeverity.INFO
            },
            signalClass = if (reason == REASON_SIM_INVALID) SignalClass.MEDIUM else SignalClass.WEAK,
            incidentType = if (reason == REASON_NOT_SEEN) IncidentType.INFO_ONLY else IncidentType.LOCKED_OUT,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = PHENOMENON,
            tags = emptyList(),
            clusterKey = ctx.cellKey?.let { CellKeys.fromProto(it) } ?: Finding.NO_CLUSTER,
            evidenceSeqs = evidence.sorted().distinct(),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = confidenceOf(confidence),
            cellKey = ctx.cellKey,
            tsElapsedNs = now,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
            formatArgs = reject?.value?.takeIf { it >= 0 }?.let { listOf(FindingFormatArg.Number(it.toLong())) }.orEmpty(),
        )
        return AnalyzerStep(next.encode(), listOf(finding))
    }

    /** True for a protected reject, false for an unprotected one, null when it is not known. */
    private fun protectionOf(reject: RejectReceived): Boolean? = when (reject.protection) {
        RejectReceived.Protection.PROTECTION_PROTECTED -> true
        RejectReceived.Protection.PROTECTION_UNPROTECTED -> false
        // Older producers set only the flag. A set flag is sure; a clear flag can be a default.
        else -> if (reject.protected_) true else null
    }

    private fun confidenceOf(rank: Int): Confidence = when (rank) {
        3 -> Confidence.CONFIDENCE_HIGH
        2 -> Confidence.CONFIDENCE_MEDIUM
        else -> Confidence.CONFIDENCE_LOW
    }

    companion object {
        const val ID: String = "sim_invalid_lockout"
        const val VERSION: Int = 3
        const val REASON_SIM_INVALID: String = "sim_invalid_after_reject"
        const val REASON_DENIED: String = "denied_after_reject"
        const val REASON_NOT_SEEN: String = "denied_reject_not_seen"
        const val PHENOMENON: String = "sim_invalid_lockout.locked_out"

        /** Reject causes that mark the SIM as not valid: illegal UE, illegal ME, EPS not allowed, both not allowed. */
        val SIM_INVALID_CAUSES: Set<Int> = setOf(3, 6, 7, 8)

        /** The window between the reject (and the signal sample) and the state change: 60 seconds. */
        const val WINDOW_NS: Long = 60_000_000_000L

        /** The weakest RSRP that counts as good signal. */
        const val MIN_RSRP_DBM: Int = -100

        private const val UNKNOWN_PROTECTION = -1
        /** RSRP values that a real cell can report. 0 is a missing value, and INT32_MIN means absent. */
        private val VALID_RSRP_DBM: IntRange = -140..-44
    }
}
