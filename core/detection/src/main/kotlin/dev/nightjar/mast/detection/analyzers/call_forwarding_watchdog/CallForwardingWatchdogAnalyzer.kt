package dev.nightjar.mast.detection.analyzers.call_forwarding_watchdog

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.ForwardingState
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SimChanged
import javax.inject.Inject

/**
 * Finds call forwarding that changed on the network without the user.
 *
 * The forwarding source asks the network. This analyzer compares each answer with the last known state of the lane.
 *
 * - [REASON_CHANGED]: a forwarding service (unconditional, busy, no reply, not reachable) became
 *   active, or its target changed, against a known earlier state, and no forwarding change was in
 *   the enforcement journal in the last [JOURNAL_WINDOW_NS].
 * - [REASON_BASELINE]: the first answer for a service with no known state shows forwarding already
 *   active. Information only.
 * - [REASON_BY_USER]: an answer after a dialer code or a settings change (trigger after MMI or
 *   user) that turned forwarding on or changed its target. It updates the known state and gives an
 *   information row only ("Was this you?"). The Android source marks an answer as made by the user
 *   when the screen is on and the phone is in use.
 * - A refused query (unsupported), a failed or unknown answer and an unknown service give no
 *   finding and keep the known state.
 * - A SIM change, removal or eSIM profile switch clears the known state: the next answer is a new
 *   baseline.
 * - Call waiting, caller ID and barring answers are kept but give no finding.
 * - Findings below medium confidence are not made. A time jump backwards ends the journal window.
 */
class CallForwardingWatchdogAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(CapabilityId("obs.ss.forwarding_query"), CapabilityId("ctx.journal")),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(CallForwardingWatchdogDescriptor.YAML) }

    override fun initialState(): ByteArray = CallForwardingWatchdogState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val forwarding = event.forwarding_state
        val enforcement = event.enforcement_event
        val sim = event.sim_changed
        if (forwarding == null && enforcement == null && sim == null) return AnalyzerStep.unchanged(state)
        val now = event.ts_elapsed_ns
        val decoded = CallForwardingWatchdogState.decode(state)
        val jumped = decoded.lastNs != Long.MIN_VALUE && now < decoded.lastNs
        val old = (if (jumped) decoded.copy(journalNs = null) else decoded).copy(lastNs = now)
        return when {
            forwarding != null -> onAnswer(old, forwarding, event, ctx)
            enforcement != null ->
                AnalyzerStep((if (isForwardingChange(enforcement)) old.copy(journalNs = now) else old).encode())
            sim != null -> AnalyzerStep((if (sim.change in RESETTING_CHANGES) old.copy(known = emptyList()) else old).encode())
            else -> AnalyzerStep(old.encode())
        }
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** No time-based work: the journal window only filters answers when they arrive. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun onAnswer(old: CallForwardingWatchdogState, answer: ForwardingState, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        val service = answer.service
        if (service == ForwardingState.Service.SERVICE_UNSPECIFIED) return AnalyzerStep(old.encode())
        // Unsupported, error and unknown answers say nothing about the forwarding state.
        if (answer.result != ForwardingState.Result.RESULT_OK) return AnalyzerStep(old.encode())
        val target = answer.target_hash?.value_?.takeIf { it.size > 0 }?.hex()
        val known = old.of(service.value)
        // An active answer without a target keeps the known target: a missing value is not a change.
        val keptTarget = target ?: known?.targetHash?.takeIf { known.active && answer.active }
        val next = old.with(KnownService(service.value, answer.active, keptTarget))
        val byUser = answer.trigger == ForwardingState.Trigger.TRIGGER_AFTER_MMI || answer.trigger == ForwardingState.Trigger.TRIGGER_USER
        if (service !in FORWARDING_SERVICES || !answer.active) return AnalyzerStep(next.encode())
        val differs = known != null && (!known.active || (known.targetHash != null && target != null && known.targetHash != target))
        val reason = when {
            // A change that the user made is an information row only, never a finding that raises a verdict.
            byUser -> if (differs) REASON_BY_USER else return AnalyzerStep(next.encode())
            known == null -> REASON_BASELINE
            differs -> REASON_CHANGED
            else -> return AnalyzerStep(next.encode())
        }
        val journal = old.journalNs
        if (reason == REASON_CHANGED && journal != null && (event.ts_elapsed_ns - journal) in 0..JOURNAL_WINDOW_NS) {
            return AnalyzerStep(next.encode())
        }
        val confidence = if (event.confidence == Confidence.CONFIDENCE_UNSPECIFIED) Confidence.CONFIDENCE_LOW else event.confidence
        if (confidence == Confidence.CONFIDENCE_LOW) return AnalyzerStep(next.encode())
        val changed = reason == REASON_CHANGED
        val finding = Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = if (changed) RawSeverity.HIGH else RawSeverity.INFO,
            signalClass = if (changed) SignalClass.STRONG else SignalClass.WEAK,
            incidentType = if (changed) IncidentType.FORWARDING_CHANGED else IncidentType.INFO_ONLY,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = "$ID.$reason",
            tags = emptyList(),
            clusterKey = Finding.NO_CLUSTER,
            evidenceSeqs = listOf(event.seq),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = confidence,
            cellKey = null,
            tsElapsedNs = event.ts_elapsed_ns,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
            formatArgs = listOf(FindingFormatArg.Token(service.name.removePrefix("SERVICE_"))),
        )
        return AnalyzerStep(next.encode(), listOf(finding))
    }

    private fun isForwardingChange(event: EnforcementEvent): Boolean =
        event.feature_id.contains(FORWARDING_WORD) || event.action_id.contains(FORWARDING_WORD)

    companion object {
        const val ID: String = "call_forwarding_watchdog"
        const val VERSION: Int = 3
        const val REASON_CHANGED: String = "forwarding_changed"
        const val REASON_BASELINE: String = "forwarding_active_at_baseline"
        const val REASON_BY_USER: String = "forwarding_changed_by_user"

        /** A forwarding change in the journal hides answers for 10 minutes. */
        const val JOURNAL_WINDOW_NS: Long = 600_000_000_000L

        /** Journal entries whose feature or action ID has this word change forwarding. */
        private const val FORWARDING_WORD = "forwarding"

        private val FORWARDING_SERVICES: Set<ForwardingState.Service> = setOf(
            ForwardingState.Service.SERVICE_CFU,
            ForwardingState.Service.SERVICE_CFB,
            ForwardingState.Service.SERVICE_CFNRY,
            ForwardingState.Service.SERVICE_CFNRC,
        )

        private val RESETTING_CHANGES: Set<SimChanged.Change> = setOf(
            SimChanged.Change.CHANGE_INSERTED,
            SimChanged.Change.CHANGE_REMOVED,
            SimChanged.Change.CHANGE_ICCID_CHANGED,
            SimChanged.Change.CHANGE_IMSI_CHANGED,
            SimChanged.Change.CHANGE_ESIM_PROFILE_ENABLED,
            SimChanged.Change.CHANGE_ESIM_PROFILE_DISABLED,
        )
    }
}
