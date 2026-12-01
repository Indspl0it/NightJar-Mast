package dev.nightjar.mast.detection.analyzers.pipeline_health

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
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingAdd
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import javax.inject.Inject

/**
 * Watches the monitoring pipeline and records blind spots: the times when NightJar cannot see a
 * part of the radio.
 *
 * States (one blind spot at a time for each):
 * - [BRIDGE_DOWN]: the bridge reports down, silent, lost or disabled. A report with no state set,
 *   or a state that this version does not know, is no report: the last known state stays.
 * - [DIAG_SILENT]: the bridge is up, but no modem log frame arrived for [DIAG_SILENT_NS], or the
 *   bridge reports the log stream as silent. Any event from a modem log source (modem debug
 *   strings, metadata of encrypted packets, parsed signalling: a NAS, RRC, cell, system
 *   information, paging or redirect event) and any decoder statistics with frames count as a
 *   frame. An idle phone with no NAS traffic is not silent while such events come in.
 * - [LSPOSED_NOT_LOADED]: the hook module reports down, silent or lost. A disabled hook (not
 *   installed) is not a problem. An unset or unknown state is no report.
 * - [NO_NAS_5MIN]: the SIM is registered with the radio on, a NAS source exists (a NAS event or a
 *   modem log frame was seen, or the bridge is up), and no NAS event and no other modem log frame
 *   arrived for [NO_NAS_NS]. Airplane mode or radio off suppresses it. The next such event
 *   clears it.
 *
 * Each state gives a finding with the tag [TAG_START] when it starts and one with [TAG_END] and its
 * length when it clears. A monitoring gap that already ended gives one finding with [TAG_CLOSED].
 * The findings are health records: class CORROBORATION, incident type INFO_ONLY. The device-wide
 * states are reported on the lane of the lowest active SIM slot only, so two SIMs do not report
 * one bridge twice.
 *
 * Every consumed event counts whatever its confidence: a live event proves the pipeline is alive.
 * Nothing is raised without evidence: no bridge report, no hook report and no NAS source raise
 * nothing (T5 shows its permanent banner instead). A clock that goes back starts over.
 */
class PipelineHealthAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(PipelineHealthDescriptor.YAML) }

    override fun initialState(): ByteArray = PipelineHealthState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val at = event.ts_elapsed_ns
        if (at < 0) return AnalyzerStep.unchanged(state)
        var current = PipelineHealthState.decode(state)
        if (current.lastEventNs != PipelineHealthState.NONE && at < saturatingSub(current.lastEventNs, CLOCK_BACK_NS)) {
            current = PipelineHealthState()
        }
        current = current.copy(
            lastSeq = event.seq,
            lastEventNs = maxOf(current.lastEventNs, at),
            lastWallMs = if (event.ts_wall_ms > 0) event.ts_wall_ms else current.lastWallMs,
        )
        val gapFinding = event.monitoring_gap?.let { closedGap(it, event, ctx) }
        val applied = apply(current, event, ctx, at)
        val (next, findings) = reconcile(applied, at, ctx)
        return AnalyzerStep(next.encode(), listOfNotNull(gapFinding) + findings)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val current = PipelineHealthState.decode(state)
        if (nowNs < 0 || current.lastEventNs == PipelineHealthState.NONE) return AnalyzerStep.unchanged(state)
        val (next, findings) = reconcile(current, maxOf(nowNs, current.lastEventNs), ctx)
        return if (next == current && findings.isEmpty()) {
            AnalyzerStep.unchanged(state)
        } else {
            AnalyzerStep(next.encode(), findings)
        }
    }

    /**
     * The earliest time that a timer blind spot starts: the modem log silence ([DIAG_SILENT_NS])
     * or the NAS silence ([NO_NAS_NS]). A spot that is already open has no new timer work. This
     * has no SIM context, so it assumes the device lane for the modem log silence.
     */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = deadline(state, deviceLane = true)

    /**
     * As above, for the lane of [ctx]. Only the device lane (the lower SIM index) reports the modem
     * log silence, so the other lane leaves it out and keeps the NAS silence deadline. A time at
     * which the tick does nothing would be dropped by the runtime, and the NAS deadline with it.
     */
    override fun nextDeadlineNs(ctx: SimContext, state: ByteArray, nowNs: Long): Long? {
        val other = ctx.otherSim
        return deadline(state, deviceLane = other == null || ctx.sim.index < other.sim.index)
    }

    private fun deadline(state: ByteArray, deviceLane: Boolean): Long? {
        val s = PipelineHealthState.decode(state)
        if (s.lastEventNs == PipelineHealthState.NONE) return null
        val isOpen = s.open.map { it.reason }.toSet()
        var best: Long? = null
        if (deviceLane && s.bridge == BridgeKnown.UP && DIAG_SILENT !in isOpen && !s.diagSilent) {
            val lastAlive = maxOf(s.lastFrameNs, s.bridgeUpSinceNs)
            if (lastAlive != PipelineHealthState.NONE) best = saturatingAdd(lastAlive, DIAG_SILENT_NS)
        }
        val nasExpected = s.nasSeen || s.lastFrameNs != PipelineHealthState.NONE || s.bridge == BridgeKnown.UP
        if (s.registered && !s.radioOff && nasExpected && NO_NAS_5MIN !in isOpen) {
            val since = maxOf(s.lastNasNs, s.lastFrameNs, s.registeredSinceNs, s.radioOnSinceNs)
            if (since != PipelineHealthState.NONE) {
                val due = saturatingAdd(since, NO_NAS_NS)
                best = if (best == null) due else minOf(best, due)
            }
        }
        return best
    }

    private fun apply(
        state: PipelineHealthState,
        event: NormalizedEvent,
        ctx: SimContext,
        at: Long,
    ): PipelineHealthState {
        event.pipeline_health?.let { return onHealth(state, it, at) }
        event.radio_power_changed?.let { power ->
            if (event.sim != ctx.sim.index && event.sim != DEVICE_SIM) return state
            val off = power.airplane_mode || !power.radio_on
            return state.copy(
                radioOff = off,
                radioOnSinceNs = when {
                    off -> PipelineHealthState.NONE
                    state.radioOff || state.radioOnSinceNs == PipelineHealthState.NONE -> at
                    else -> state.radioOnSinceNs
                },
            )
        }
        // A modem log frame from any SIM or from no SIM proves that the log stream is alive.
        val frame = event.encrypted_log_meta != null ||
            event.source in DIAG_SOURCES ||
            event.decoder_stats?.let { it.f3_total > 0 || it.meta_total > 0 } == true
        val framed = if (frame) state.copy(lastFrameNs = at) else state
        if (event.sim != ctx.sim.index) return framed
        event.registration_state?.let { reg ->
            val registered = reg.state in REGISTERED_STATES
            val since = when {
                !registered -> PipelineHealthState.NONE
                framed.registered && framed.registeredSinceNs != PipelineHealthState.NONE -> framed.registeredSinceNs
                else -> at
            }
            return framed.copy(registered = registered, registeredSinceNs = since)
        }
        if (isNas(event)) return framed.copy(nasSeen = true, lastNasNs = at)
        return framed
    }

    private fun onHealth(
        state: PipelineHealthState,
        health: PipelineHealth,
        at: Long,
    ): PipelineHealthState {
        // A report with no state set is no report: unknown is neutral and opens no blind spot. The
        // last known state of the part stays.
        if (health.state == PipelineHealth.State.STATE_UNSPECIFIED) return state
        return onKnownHealth(state, health, at)
    }

    private fun onKnownHealth(
        state: PipelineHealthState,
        health: PipelineHealth,
        at: Long,
    ): PipelineHealthState = when (health.component) {
        PipelineHealth.Component.COMPONENT_BRIDGE, PipelineHealth.Component.COMPONENT_IPC -> {
            val bridge = when (health.state) {
                PipelineHealth.State.STATE_OK, PipelineHealth.State.STATE_DEGRADED -> BridgeKnown.UP
                in FAULT_STATES -> BridgeKnown.DOWN
                // A state that this version does not know is no report.
                else -> state.bridge
            }
            val since = if (bridge == BridgeKnown.UP) {
                if (state.bridge == BridgeKnown.UP &&
                    state.bridgeUpSinceNs != PipelineHealthState.NONE) state.bridgeUpSinceNs else at
            } else {
                PipelineHealthState.NONE
            }
            state.copy(bridge = bridge, bridgeUpSinceNs = since)
        }
        PipelineHealth.Component.COMPONENT_DIAG_STREAM -> when (health.state) {
            PipelineHealth.State.STATE_OK, PipelineHealth.State.STATE_DEGRADED -> state.copy(
                diagSilent = false,
                lastFrameNs = at,
            )
            // A stream that is down, silent, lost or disabled is not seen as alive.
            in FAULT_STATES -> state.copy(diagSilent = true)
            // A state that this version does not know is no report.
            else -> state
        }
        // The log mask part says only whether a mask set is applied. It is not a problem state.
        PipelineHealth.Component.COMPONENT_LOG_MASK -> state
        PipelineHealth.Component.COMPONENT_HOOK -> state.copy(
            hookProblem = when (health.state) {
                PipelineHealth.State.STATE_OK, PipelineHealth.State.STATE_DEGRADED -> false
                // Disabled: the hook module is not installed, so a missing heartbeat is no gap.
                PipelineHealth.State.STATE_DISABLED -> false
                // Down, silent or lost: the module reports that it is not loaded.
                PipelineHealth.State.STATE_DOWN, PipelineHealth.State.STATE_SILENT, PipelineHealth.State.STATE_LOST -> true
                // A state that this version does not know is no report.
                else -> state.hookProblem
            },
        )
        else -> state
    }

    /** Starts and ends blind spots so that the open list matches the states at [at]. */
    private fun reconcile(
        state: PipelineHealthState,
        at: Long,
        ctx: SimContext,
    ): Pair<PipelineHealthState, List<Finding>> {
        val wanted = wanted(state, at, ctx)
        val findings = ArrayList<Finding>()
        val kept = ArrayList<OpenProblem>()
        for (problem in state.open) {
            if (problem.reason in wanted) {
                kept += problem
            } else {
                val lengthS = (saturatingSub(at, problem.startNs) / NS_PER_SECOND).coerceAtLeast(0L)
                findings += finding(
                    problem.reason,
                    listOf(TAG_END, DURATION_TAG + lengthS),
                    state.lastSeq,
                    at,
                    state,
                    ctx,
                )
            }
        }
        for (reason in REASONS) {
            if (reason !in wanted || kept.any { it.reason == reason }) continue
            kept += OpenProblem(reason, at, state.lastSeq)
            findings += finding(reason, listOf(TAG_START), state.lastSeq, at, state, ctx)
        }
        return state.copy(open = kept) to findings
    }

    private fun wanted(state: PipelineHealthState, at: Long, ctx: SimContext): Set<String> {
        val wanted = HashSet<String>()
        val other = ctx.otherSim
        val deviceLane = other == null || ctx.sim.index < other.sim.index
        if (deviceLane) {
            // UNKNOWN can only come from a state saved by an older version: it is neutral.
            if (state.bridge == BridgeKnown.DOWN) wanted += BRIDGE_DOWN
            if (state.bridge == BridgeKnown.UP) {
                val lastAlive = maxOf(state.lastFrameNs, state.bridgeUpSinceNs)
                if (state.diagSilent ||
                    (lastAlive != PipelineHealthState.NONE && saturatingSub(at, lastAlive) >= DIAG_SILENT_NS)) {
                    wanted += DIAG_SILENT
                }
            }
            if (state.hookProblem) wanted += LSPOSED_NOT_LOADED
        }
        val nasExpected = state.nasSeen ||
            state.lastFrameNs != PipelineHealthState.NONE ||
            state.bridge == BridgeKnown.UP
        if (state.registered && !state.radioOff && nasExpected) {
            val since = maxOf(state.lastNasNs, state.lastFrameNs, state.registeredSinceNs, state.radioOnSinceNs)
            if (since != PipelineHealthState.NONE && saturatingSub(at, since) >= NO_NAS_NS) wanted += NO_NAS_5MIN
        }
        return wanted
    }

    /** A gap that already ended: one closed blind-spot record. An open gap is left to the states. */
    private fun closedGap(gap: MonitoringGap, event: NormalizedEvent, ctx: SimContext): Finding? {
        if (gap.end_elapsed_ns <= gap.start_elapsed_ns || gap.start_elapsed_ns < 0) return null
        val other = ctx.otherSim
        if (other != null && ctx.sim.index > other.sim.index) return null
        val reason = when (gap.reason) {
            MonitoringGap.Reason.REASON_BRIDGE_DOWN -> BRIDGE_DOWN
            // Boot, app kill, ring overflow, modem restart and unknown reasons: no modem logs.
            else -> DIAG_SILENT
        }
        val lengthS = (saturatingSub(gap.end_elapsed_ns, gap.start_elapsed_ns) / NS_PER_SECOND).coerceAtLeast(0L)
        return finding(
            reason,
            listOf(
                TAG_CLOSED,
                DURATION_TAG + lengthS,
                GAP_REASON_TAG + gap.reason.name.removePrefix("REASON_").lowercase(),
            ),
            event.seq,
            event.ts_elapsed_ns,
            PipelineHealthState(lastWallMs = event.ts_wall_ms),
            ctx,
        )
    }

    private fun finding(
        reason: String,
        tags: List<String>,
        seq: Long,
        at: Long,
        state: PipelineHealthState,
        ctx: SimContext,
    ): Finding {
        val wall = if (state.lastWallMs > 0 && state.lastEventNs != PipelineHealthState.NONE) {
            saturatingAdd(state.lastWallMs, (saturatingSub(at, state.lastEventNs) / NS_PER_MS).coerceAtLeast(0L))
        } else {
            state.lastWallMs.coerceAtLeast(0L)
        }
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.INFO,
            signalClass = SignalClass.CORROBORATION,
            incidentType = IncidentType.INFO_ONLY,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = "$ID.$reason",
            tags = tags,
            clusterKey = Finding.NO_CLUSTER,
            evidenceSeqs = listOf(seq),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = Confidence.CONFIDENCE_LOW,
            cellKey = null,
            tsElapsedNs = at,
            tsEpochMs = wall,
        )
    }

    private fun isNas(event: NormalizedEvent): Boolean =
        event.nas_procedure_observed != null || event.identity_requested != null ||
            event.security_mode_observed != null || event.reject_received != null

    companion object {
        const val ID: String = "pipeline_health"
        const val VERSION: Int = 4

        const val DIAG_SILENT: String = "diag_silent"
        const val NO_NAS_5MIN: String = "no_nas_5min"
        const val BRIDGE_DOWN: String = "bridge_down"
        const val LSPOSED_NOT_LOADED: String = "lsposed_not_loaded"

        /** Every state, in the order the findings report them. */
        val REASONS: List<String> = listOf(BRIDGE_DOWN, DIAG_SILENT, LSPOSED_NOT_LOADED, NO_NAS_5MIN)

        /** Tags of the findings. */
        const val TAG_START: String = "blind_spot:start"
        const val TAG_END: String = "blind_spot:end"
        const val TAG_CLOSED: String = "blind_spot:closed"
        const val DURATION_TAG: String = "duration_s:"
        const val GAP_REASON_TAG: String = "gap_reason:"

        /** No modem log frame for this long while the bridge is up: 60 seconds. */
        const val DIAG_SILENT_NS: Long = 60_000_000_000L

        /** No NAS event and no other modem log frame for this long while registered: 5 minutes. */
        const val NO_NAS_NS: Long = 300_000_000_000L

        private const val NS_PER_SECOND: Long = 1_000_000_000L
        private const val NS_PER_MS: Long = 1_000_000L
        private const val DEVICE_SIM: Int = -1
        private const val CLOCK_BACK_NS: Long = 60_000_000_000L

        /** The sources that come from the modem log stream. */
        private val DIAG_SOURCES: Set<Source> = setOf(Source.SOURCE_F3, Source.SOURCE_META, Source.SOURCE_OTA)

        /** The reported states that prove a fault of the bridge or the log stream. */
        private val FAULT_STATES: Set<PipelineHealth.State> = setOf(
            PipelineHealth.State.STATE_DOWN,
            PipelineHealth.State.STATE_SILENT,
            PipelineHealth.State.STATE_LOST,
            PipelineHealth.State.STATE_DISABLED,
        )

        private val REGISTERED_STATES: Set<RegistrationState.State> = setOf(
            RegistrationState.State.STATE_REGISTERED_HOME,
            RegistrationState.State.STATE_REGISTERED_ROAMING,
            RegistrationState.State.STATE_CONNECTED,
            RegistrationState.State.STATE_IDLE,
        )

        private val REQUIRES: Set<CapabilityId> = setOf(CapabilityId("obs.pipeline.health"))
    }
}
