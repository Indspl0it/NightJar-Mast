package dev.nightjar.mast.detection.analyzers.crash_correlator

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
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryAnalyzer
import dev.nightjar.mast.detection.analyzers.common.ModemSubsystems
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.addOpenTxn
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.clusterKeyOf
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.hasValidCellId
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.hasValidPlmn
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.openTxnActive
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingAdd
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub
import dev.nightjar.mast.detection.runtime.exec.DeviceEventReporter
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.ProcessCrash
import nightjar.contract.v1.Source
import java.util.Optional
import javax.inject.Inject

/**
 * Ties each modem restart and each telephony app crash to the last events before it.
 *
 * - A ring buffer per SIM holds the consumed events of the last [RING_WINDOW_NS] or the last
 *   [RING_MAX_EVENTS], whichever is smaller. It is part of the checkpointed state, so it survives a
 *   short app restart. A restart of the phone, or a long stop of the app, drops it. Only the modem
 *   build is history ([HistoryAnalyzer]): it is saved apart from the checkpoint and comes back.
 * - A restart is a modem crash event (the modem subsystem goes to crashed, or a devcoredump) of at
 *   least MEDIUM confidence. Events of one crash (state change and devcoredump) count once.
 * - The evidence is frozen at the crash: the last serving cell, the last RRC or NAS event, the last
 *   call or SIP event and the last SIM event (each `unknown` when the buffer does not hold one) and the ring-buffer slice. With no modem-log event in the slice the detail
 *   tag [TAG_NA_TIER] marks the modem-log part as not available on this phone.
 * - Same cell: the same NCI, ECI or CI on the same network, or the same ARFCN, PCI and TAC when the
 *   cell ID is not known. An unknown cell never matches.
 * - A restart waits up to [BUILD_WAIT_NS] for the modem build after it. A build that differs from
 *   the build before the crash means an update: no signal, only the info row [REASON_UPDATE].
 * - A NightJar enforcement event less than [SELF_WINDOW_NS] before the crash, or an open NightJar
 *   transaction, means NightJar caused it: no signal, only the info row [REASON_SELF].
 * - A device reboot (the elapsed clock goes back) drops the waiting restart and starts over.
 * - Raised restarts give [REASON_RESTART]; a restart on a cell that had one in the last
 *   [REPEAT_WINDOW_NS] also gives [REASON_REPEAT]; 3 or more in that window give [REASON_RATE] once
 *   a window. All carry the crash ID tag, so the verdict engine counts one restart once.
 * - A crash of the phone process or the IMS service gives
 *   [REASON_APP] with the process name and the same ring-buffer snapshot. Only a NightJar restart
 *   action explains it: a start or end marker (enforcement event of the feature
 *   [RESTART_FEATURE]) less than [SELF_WINDOW_NS] before, or a restart that has not ended, gives
 *   only the info row [REASON_SELF]. Any other NightJar change, also an automatic reaction, does not
 *   stop the phone process, so a crash after it is still raised.
 * - The analyzer only reads. No context gate lowers a crash.
 */
class CrashCorrelatorAnalyzer @Inject constructor(
    private val modemSubsystems: Optional<ModemSubsystems>,
) : Analyzer, HistoryAnalyzer, DeviceEventReporter {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy {
        AnalyzerDescriptorYaml.decode(CrashCorrelatorDescriptor.YAML)
    }

    override fun initialState(): ByteArray = CrashCorrelatorState().encode()

    override val historyVersion: Int = HISTORY_VERSION

    override fun exportHistory(state: ByteArray): ByteArray? = historyOf(state)

    override fun importHistory(history: ByteArray): ByteArray? = historyOf(history)

    // The history is a state with the modem build only, so one function reads both. Bytes that do
    // not parse decode to an empty state, which has no modem build: that gives null.
    private fun historyOf(bytes: ByteArray): ByteArray? =
        CrashCorrelatorState.decode(bytes).takeIf { it.baseband.isNotEmpty() }?.historyOnly()?.encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val at = event.ts_elapsed_ns
        if (at < 0) return AnalyzerStep.unchanged(state)
        var current = CrashCorrelatorState.decode(state)
        if (current.lastEventNs != CrashCorrelatorState.NONE &&
            at < saturatingSub(current.lastEventNs, REBOOT_BACK_NS)) {
            // A device reboot: the elapsed clock started again. Only the modem build carries over,
            // so an update across the reboot is still seen.
            current = CrashCorrelatorState(baseband = current.baseband, ringOverflow = current.ringOverflow)
        }
        val findings = ArrayList<Finding>()
        // A restart that waited long enough is raised before the next event changes the state.
        current = resolveTimedOut(current, at, ctx, findings)
        current = record(current, event, at)

        event.enforcement_event?.let { current = onEnforcement(current, it, at) }
        event.modem_build_info?.let { build ->
            val version = build.baseband_version.trim().take(MAX_BASEBAND)
            if (version.isNotEmpty()) {
                val pending = current.pending
                if (pending != null && at >= pending.atNs) {
                    current = current.copy(pending = null)
                    current = if (pending.basebandBefore.isNotEmpty() && pending.basebandBefore != version) {
                        findings += infoRow(REASON_UPDATE, pending, ctx)
                        current
                    } else {
                        raise(current, pending, ctx, findings)
                    }
                }
                current = current.copy(baseband = version)
            }
        }
        event.cell_observed?.let { cell ->
            val key = cell.cell
            if (cell.serving &&
                key != null &&
                known(event.confidence) &&
                (matchKeyOf(key) != null || clusterKeyOf(key) != null)) {
                current = current.copy(lastCell = encodeCell(key))
            }
        }
        event.modem_crash?.let { crash -> current = onCrash(current, crash, event, ctx, findings) }
        event.process_crash?.let { crash -> current = onAppCrash(current, crash, event, ctx, findings) }
        return AnalyzerStep(current.encode(), findings)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val current = CrashCorrelatorState.decode(state)
        if (nowNs < 0 || current.lastEventNs == CrashCorrelatorState.NONE) return AnalyzerStep.unchanged(state)
        val findings = ArrayList<Finding>()
        var next = resolveTimedOut(current, nowNs, ctx, findings)
        val history = pruned(next.history, nowNs)
        if (history.size != next.history.size) next = next.copy(history = history)
        return if (next == current) AnalyzerStep.unchanged(state) else AnalyzerStep(next.encode(), findings)
    }

    /**
     * The end of the modem build wait of a pending restart: the tick then reports it. The history
     * of earlier restarts only drops old entries at a tick, and every event drops them too, so it
     * sets no deadline. Null for a state with no event.
     */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? {
        val current = CrashCorrelatorState.decode(state)
        if (current.lastEventNs == CrashCorrelatorState.NONE) return null
        return current.pending?.let { saturatingAdd(it.atNs, BUILD_WAIT_NS) }
    }

    /** Adds [event] to the ring buffer and drops the entries that are too old or too many. */
    private fun record(state: CrashCorrelatorState, event: NormalizedEvent, at: Long): CrashCorrelatorState {
        val newest = maxOf(state.lastEventNs, at)
        val entry = RingEntry(event.seq, at, kindOf(event), event.source in MODEM_LOG_SOURCES)
        val fresh = (state.ring + entry).filter { saturatingSub(newest, it.tsNs) <= RING_WINDOW_NS }
        val overflow = (fresh.size - RING_MAX_EVENTS).coerceAtLeast(0)
        return state.copy(
            ring = if (overflow > 0) fresh.drop(overflow) else fresh,
            ringOverflow = saturatingAdd(state.ringOverflow, overflow.toLong()),
            lastEventNs = newest,
        )
    }

    private fun onEnforcement(
        state: CrashCorrelatorState,
        step: EnforcementEvent,
        at: Long,
    ): CrashCorrelatorState {
        val journal = onJournal(state, step, at)
        if (step.feature_id != RESTART_FEATURE || step.phase == EnforcementEvent.Phase.PHASE_DRIFT) return journal
        // The start or end marker of a NightJar restart action: the only own change that explains
        // a crash of the phone process or the IMS service.
        val restartTxns = when (step.phase) {
            EnforcementEvent.Phase.PHASE_BEGIN -> addOpenTxn(journal.restartTxns, step.txn_id, MAX_OPEN_TXNS)
            else -> journal.restartTxns - step.txn_id
        }
        return journal.copy(restartTxns = restartTxns, lastRestartMarkNs = at)
    }

    /** Every NightJar enforcement event: the own-change rule of a modem restart. */
    private fun onJournal(
        state: CrashCorrelatorState,
        step: EnforcementEvent,
        at: Long,
    ): CrashCorrelatorState = when (step.phase) {
        // Drift is a change that NightJar found, not one that NightJar made.
        EnforcementEvent.Phase.PHASE_DRIFT -> state
        EnforcementEvent.Phase.PHASE_COMMITTED,
        EnforcementEvent.Phase.PHASE_ABORTED,
        EnforcementEvent.Phase.PHASE_FAILED,
        EnforcementEvent.Phase.PHASE_REVERTED,
        -> state.copy(openTxns = state.openTxns - step.txn_id, lastJournalNs = at)
        // Begin, applied, verified, suspended and every phase whose meaning is not known.
        else -> state.copy(openTxns = addOpenTxn(state.openTxns, step.txn_id, MAX_OPEN_TXNS), lastJournalNs = at)
    }

    private fun onCrash(
        state: CrashCorrelatorState,
        crash: ModemCrash,
        event: NormalizedEvent,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): CrashCorrelatorState {
        if (!known(event.confidence) || !isModem(crash.subsystem)) return state
        if (crash.unseen_restarts > 0) findings += unseenRow(crash.unseen_restarts, event, ctx)
        if (crash.to_state != ModemCrash.ModemState.MODEM_STATE_CRASHED && !crash.devcoredump) return state
        val at = event.ts_elapsed_ns
        val id = if (crash.crash_marker_seq != 0L) crash.crash_marker_seq else event.seq
        val sameCrash = id == state.lastCrashId ||
            (state.lastCrashNs != CrashCorrelatorState.NONE && saturatingSub(at, state.lastCrashNs) in 0..SAME_CRASH_NS)
        if (sameCrash) return state
        // An earlier restart that still waits for the modem build is raised first.
        var current = state.pending?.let { raise(state.copy(pending = null), it, ctx, findings) } ?: state
        current = current.copy(lastCrashId = id, lastCrashNs = at)

        val reported = crash.last_cell?.takeIf { matchKeyOf(it) != null || clusterKeyOf(it) != null }
        val cell = reported ?: decodeCell(current.lastCell) ?: ctx.cellKey
        val matchKey = cell?.let { matchKeyOf(it) }.orEmpty()
        val cluster = cell?.let { clusterKeyOf(it) } ?: Finding.NO_CLUSTER
        val slice = current.ring
        val tags = buildList {
            add(CRASH_ID_TAG_PREFIX + id)
            add(TAG_LAST_CELL + (cell?.let { clusterKeyOf(it) } ?: UNKNOWN))
            addAll(lastOfKindTags(slice, event.seq))
            add(TAG_SLICE + slice.size)
            if (current.ringOverflow > 0) add(TAG_RING_DROPPED + current.ringOverflow)
            if (crash.devcoredump) add(TAG_DEVCOREDUMP)
            if (slice.none { it.modemLog }) add(TAG_NA_TIER)
        }
        val pending = PendingRestart(
            crashId = id,
            atNs = at,
            wallMs = event.ts_wall_ms.coerceAtLeast(0L),
            confidence = rank(event.confidence),
            matchKey = matchKey,
            cluster = cluster,
            cell = cell?.let { encodeCell(it) } ?: ByteArray(0),
            tags = tags,
            evidence = (listOf(event.seq) + slice.map { it.seq }).distinct(),
            basebandBefore = current.baseband,
        )
        if (ownChange(current, at)) {
            findings += infoRow(REASON_SELF, pending, ctx)
            return current
        }
        return current.copy(pending = pending)
    }

    private fun onAppCrash(
        state: CrashCorrelatorState,
        crash: ProcessCrash,
        event: NormalizedEvent,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): CrashCorrelatorState {
        if (!known(event.confidence)) return state
        val pkg = crash.package_.trim()
        val telephony = crash.process in TELEPHONY_PROCESSES || pkg in TELEPHONY_PACKAGES
        if (!telephony) return state
        val name = processName(crash.process, pkg)
        val at = event.ts_elapsed_ns
        val repeat = name == state.lastAppCrash && state.lastAppCrashNs != CrashCorrelatorState.NONE &&
            saturatingSub(at, state.lastAppCrashNs) in 0..SAME_APP_CRASH_NS
        val next = state.copy(lastAppCrash = name, lastAppCrashNs = at)
        if (repeat) return next
        val slice = state.ring
        val cell = decodeCell(state.lastCell) ?: ctx.cellKey
        val tags = buildList {
            add(TAG_PROCESS + name)
            add(TAG_LAST_CELL + (cell?.let { clusterKeyOf(it) } ?: UNKNOWN))
            addAll(lastOfKindTags(slice, event.seq))
            add(TAG_SLICE + slice.size)
            if (state.ringOverflow > 0) add(TAG_RING_DROPPED + state.ringOverflow)
            if (slice.none { it.modemLog }) add(TAG_NA_TIER)
        }
        if (ownRestart(state, at)) {
            // NightJar's own restart action stopped the process: only the info row, as for a modem
            // restart that NightJar caused. No signal. Another NightJar change does not count: it
            // does not stop the phone process, so a crash after it stays a real finding.
            findings += finding(
                reason = REASON_SELF,
                raw = RawSeverity.INFO,
                signalClass = SignalClass.CORROBORATION,
                tags = tags + (TAG_TIMELINE + STRING_SELF),
                cluster = cell?.let { clusterKeyOf(it) } ?: Finding.NO_CLUSTER,
                evidence = (listOf(event.seq) + slice.map { it.seq }).distinct(),
                confidence = event.confidence,
                cell = cell,
                atNs = at,
                wallMs = event.ts_wall_ms.coerceAtLeast(0L),
                ctx = ctx,
                incidentType = IncidentType.MODEM_CRASHED,
            )
            return next
        }
        findings += finding(
            reason = REASON_APP,
            raw = RawSeverity.LOW,
            signalClass = SignalClass.MEDIUM,
            tags = tags,
            cluster = cell?.let { clusterKeyOf(it) } ?: Finding.NO_CLUSTER,
            evidence = (listOf(event.seq) + slice.map { it.seq }).distinct(),
            confidence = event.confidence,
            cell = cell,
            atNs = at,
            wallMs = event.ts_wall_ms.coerceAtLeast(0L),
            ctx = ctx,
            formatArgs = listOf(FindingFormatArg.Token(name)),
        )
        return next
    }

    /**
     * True when NightJar caused what happens at [at]: a NightJar enforcement event (a radio change
     * or the start or end marker of a restart action) at most [SELF_WINDOW_NS] before it, or an
     * open NightJar transaction.
     */
    private fun ownChange(state: CrashCorrelatorState, at: Long): Boolean =
        (state.lastJournalNs != CrashCorrelatorState.NONE &&
            saturatingSub(at, state.lastJournalNs) in -CLOCK_SKEW_NS..SELF_WINDOW_NS) ||
            openTxnActive(state.openTxns, state.lastJournalNs, CrashCorrelatorState.NONE, at)

    /**
     * True when a NightJar restart action explains what happens at [at]: its start or end marker
     * (an enforcement event of the feature [RESTART_FEATURE]) at most [SELF_WINDOW_NS] before it,
     * or a restart action that has started and not ended yet.
     */
    private fun ownRestart(state: CrashCorrelatorState, at: Long): Boolean =
        (state.lastRestartMarkNs != CrashCorrelatorState.NONE &&
            saturatingSub(at, state.lastRestartMarkNs) in -CLOCK_SKEW_NS..SELF_WINDOW_NS) ||
            openTxnActive(state.restartTxns, state.lastRestartMarkNs, CrashCorrelatorState.NONE, at)

    private fun resolveTimedOut(
        state: CrashCorrelatorState,
        at: Long,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): CrashCorrelatorState {
        val pending = state.pending ?: return state
        if (saturatingSub(at, pending.atNs) < BUILD_WAIT_NS) return state
        // No modem build after the restart: the update cannot be shown, so the restart is raised.
        return raise(state.copy(pending = null), pending, ctx, findings)
    }

    /** Raises [pending]: the restart, the repeat on the same cell and the restart rate. */
    private fun raise(
        state: CrashCorrelatorState,
        pending: PendingRestart,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): CrashCorrelatorState {
        val recent = pruned(state.history, pending.atNs)
        val repeated = pending.matchKey.isNotEmpty() && recent.any { it.matchKey == pending.matchKey }
        val history = (recent + PastRestart(pending.matchKey, pending.atNs)).takeLast(MAX_HISTORY)
        val confidence = if (pending.confidence >= rank(Confidence.CONFIDENCE_HIGH)) {
            Confidence.CONFIDENCE_HIGH
        } else {
            Confidence.CONFIDENCE_MEDIUM
        }
        val cell = decodeCell(pending.cell)
        fun make(reason: String, raw: RawSeverity, signalClass: SignalClass, cluster: String) = finding(
            reason,
            raw,
            signalClass,
            pending.tags,
            cluster,
            pending.evidence,
            confidence,
            cell,
            pending.atNs,
            pending.wallMs,
            ctx,
        )
        findings += make(REASON_RESTART, RawSeverity.LOW, SignalClass.MEDIUM, pending.cluster)
        if (repeated) findings += make(REASON_REPEAT, RawSeverity.LOW, SignalClass.MEDIUM, pending.cluster)
        val rateDue = history.size >= RATE_THRESHOLD &&
            (state.lastRateNs == CrashCorrelatorState.NONE ||
                saturatingSub(pending.atNs, state.lastRateNs) !in 0..REPEAT_WINDOW_NS)
        if (rateDue) findings += make(REASON_RATE, RawSeverity.HIGH, SignalClass.MEDIUM, Finding.NO_CLUSTER)
        return state.copy(history = history, lastRateNs = if (rateDue) pending.atNs else state.lastRateNs)
    }

    /**
     * The info row for restarts that came while NightJar was not running and have no event of their
     * own (the client carries their number on the newest made-up restart event).
     */
    private fun unseenRow(count: Int, event: NormalizedEvent, ctx: SimContext): Finding = finding(
        reason = REASON_UNSEEN,
        raw = RawSeverity.INFO,
        signalClass = SignalClass.CORROBORATION,
        tags = listOf(TAG_TIMELINE + STRING_UNSEEN),
        cluster = Finding.NO_CLUSTER,
        evidence = listOf(event.seq),
        confidence = event.confidence,
        cell = null,
        atNs = event.ts_elapsed_ns,
        wallMs = event.ts_wall_ms.coerceAtLeast(0L),
        ctx = ctx,
        formatArgs = listOf(FindingFormatArg.Count(count.toLong().coerceAtMost(FindingFormatArg.MAX_PLAIN_NUMBER))),
        incidentType = IncidentType.MODEM_CRASHED,
    )

    private fun infoRow(reason: String, pending: PendingRestart, ctx: SimContext): Finding = finding(
        reason = reason,
        raw = RawSeverity.INFO,
        signalClass = SignalClass.CORROBORATION,
        tags = pending.tags + (TAG_TIMELINE + if (reason == REASON_SELF) STRING_SELF else STRING_UPDATE),
        cluster = pending.cluster,
        evidence = pending.evidence,
        confidence = if (pending.confidence >= rank(Confidence.CONFIDENCE_HIGH)) {
            Confidence.CONFIDENCE_HIGH
        } else {
            Confidence.CONFIDENCE_MEDIUM
        },
        cell = decodeCell(pending.cell),
        atNs = pending.atNs,
        wallMs = pending.wallMs,
        ctx = ctx,
        incidentType = IncidentType.MODEM_CRASHED,
    )

    private fun finding(
        reason: String,
        raw: RawSeverity,
        signalClass: SignalClass,
        tags: List<String>,
        cluster: String,
        evidence: List<Long>,
        confidence: Confidence,
        cell: CellKey?,
        atNs: Long,
        wallMs: Long,
        ctx: SimContext,
        formatArgs: List<FindingFormatArg> = emptyList(),
        incidentType: IncidentType = IncidentType.MODEM_CRASHED,
    ): Finding = Finding(
        analyzerId = ID,
        analyzerVersion = VERSION,
        // Every finding is about a modem restart or crash, or a crash of the NightJar process. Those
        // events are device-wide (SIM -1), so the finding is about the device, not about SIM 1.
        sim = SimSlot.DEVICE,
        rawSeverity = raw,
        signalClass = signalClass,
        incidentType = incidentType,
        reason = reason,
        signalKey = "$ID.$reason",
        phenomenon = "$ID.$reason",
        tags = tags,
        clusterKey = cluster,
        evidenceSeqs = evidence,
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = confidence,
        cellKey = cell,
        tsElapsedNs = atNs,
        tsEpochMs = wallMs,
        formatArgs = formatArgs,
    )

    private fun lastOfKindTags(slice: List<RingEntry>, exclude: Long): List<String> = LAST_OF_KIND.map { (kind, tag) ->
        val last = slice.lastOrNull { it.kind == kind && it.seq != exclude }
        tag + (last?.seq?.toString() ?: UNKNOWN)
    }

    private fun pruned(history: List<PastRestart>, at: Long): List<PastRestart> =
        history.filter { saturatingSub(at, it.atNs) in 0..REPEAT_WINDOW_NS }

    private fun kindOf(event: NormalizedEvent): EventKind = when {
        event.cell_observed != null -> EventKind.CELL
        event.rrc_event_observed != null || event.nas_procedure_observed != null || event.reject_received != null ||
            event.identity_requested != null || event.security_mode_observed != null -> EventKind.RRC_NAS
        event.call_state_changed != null || event.ims_status != null -> EventKind.CALL_SIP
        event.sim_changed != null -> EventKind.SIM
        event.modem_crash != null || event.process_crash != null -> EventKind.CRASH
        else -> EventKind.OTHER
    }

    private fun known(confidence: Confidence): Boolean = rank(confidence) >= rank(Confidence.CONFIDENCE_MEDIUM)

    /**
     * True for a modem subsystem name of the device profile. A crash event with no subsystem name
     * counts too, but only when the profile knows the modem names: with no names (an unknown
     * device) no restart is taken as a modem restart.
     */
    private fun isModem(subsystem: String): Boolean {
        val names = modemSubsystems.map { it.names() }.orElse(emptySet())
        if (names.isEmpty()) return false
        return subsystem.isBlank() || ModemSubsystems.matches(modemSubsystems, subsystem)
    }

    private fun processName(process: ProcessCrash.Process, pkg: String): String {
        if (pkg.isNotEmpty() &&
            pkg.length <= FindingFormatArg.MAX_TOKEN_CHARS &&
            TOKEN.matches(pkg) &&
            !DIGIT_RUN.containsMatchIn(pkg)) return pkg
        return when (process) {
            ProcessCrash.Process.PROCESS_PHONE -> "com.android.phone"
            ProcessCrash.Process.PROCESS_IMS -> "ims"
            else -> "telephony"
        }
    }

    companion object {
        const val ID: String = "crash_correlator"
        const val VERSION: Int = 4

        /** The version of the history bytes. */
        const val HISTORY_VERSION: Int = 1

        const val REASON_RESTART: String = "modem_restart"
        const val REASON_REPEAT: String = "modem_restart_repeat_same_cell"
        const val REASON_APP: String = "telephony_app_crash"
        const val REASON_RATE: String = "restart_rate_high"

        /** Info rows: class CORROBORATION, incident type MODEM_CRASHED, so they never raise a verdict. */
        const val REASON_SELF: String = "restart_self"

        /**
         * The feature ID of the start and end markers that the app restart actions send (the same
         * text as the marker feature of the app restart wiring).
         */
        const val RESTART_FEATURE: String = "restart"
        const val REASON_UPDATE: String = "restart_after_update"
        const val REASON_UNSEEN: String = "restart_unseen"

        /** The reasons that raise a signal. */
        val SIGNAL_REASONS: List<String> = listOf(REASON_RESTART, REASON_REPEAT, REASON_APP, REASON_RATE)

        /** Every reason of the signals list: the signals and the info rows. */
        val REASONS: List<String> = SIGNAL_REASONS + listOf(REASON_SELF, REASON_UPDATE, REASON_UNSEEN)

        const val CRASH_ID_TAG_PREFIX: String = "crash_id:"
        const val TAG_LAST_CELL: String = "last_cell:"
        const val TAG_LAST_RRC_NAS: String = "last_rrc_nas:"
        const val TAG_LAST_CALL: String = "last_call:"
        const val TAG_LAST_SIM: String = "last_sim:"
        const val TAG_SLICE: String = "slice_events:"
        const val TAG_RING_DROPPED: String = "ring_dropped:"
        const val TAG_PROCESS: String = "process:"
        const val TAG_DEVCOREDUMP: String = "devcoredump"
        const val TAG_TIMELINE: String = "timeline:"
        const val TAG_NA_TIER: String = "detail:crash_correlator_na_tier"
        const val STRING_SELF: String = "crash_correlator_reason_self"
        const val STRING_UPDATE: String = "crash_correlator_reason_update"
        const val STRING_UNSEEN: String = "crash_correlator_reason_unseen"
        const val UNKNOWN: String = "unknown"

        /** The ring buffer keeps at most this much time: 120 seconds. */
        const val RING_WINDOW_NS: Long = 120_000_000_000L

        /** The ring buffer keeps at most this many events. */
        const val RING_MAX_EVENTS: Int = 4_000

        /** Two restarts on one cell in this window are a repeat: 24 hours. */
        const val REPEAT_WINDOW_NS: Long = 24L * 3_600_000_000_000L

        /** This many restarts in [REPEAT_WINDOW_NS] give the rate reason. */
        const val RATE_THRESHOLD: Int = 3

        /** A NightJar enforcement event this long before a crash makes it NightJar's: 30 seconds. */
        const val SELF_WINDOW_NS: Long = 30_000_000_000L

        /** A restart waits this long for the modem build after it: 120 seconds. */
        const val BUILD_WAIT_NS: Long = 120_000_000_000L

        /** Crash events this close together are one crash: 60 seconds. */
        const val SAME_CRASH_NS: Long = 60_000_000_000L

        /** Crashes of one process this close together count once: 10 seconds. */
        const val SAME_APP_CRASH_NS: Long = 10_000_000_000L

        internal const val MAX_HISTORY: Int = 32
        internal const val MAX_OPEN_TXNS: Int = 16

        private const val MAX_BASEBAND: Int = 128
        private const val REBOOT_BACK_NS: Long = 60_000_000_000L
        private const val CLOCK_SKEW_NS: Long = 5_000_000_000L
        private const val MAX_CID_DIGITS: Int = 20

        private val TOKEN = Regex("^[A-Za-z0-9_.-]+$")
        private val DIGIT_RUN = Regex("[0-9]{${FindingFormatArg.MAX_DIGIT_RUN + 1},}")

        private val LAST_OF_KIND: List<Pair<EventKind, String>> = listOf(
            EventKind.RRC_NAS to TAG_LAST_RRC_NAS,
            EventKind.CALL_SIP to TAG_LAST_CALL,
            EventKind.SIM to TAG_LAST_SIM,
        )

        private val MODEM_LOG_SOURCES: Set<Source> = setOf(Source.SOURCE_F3, Source.SOURCE_META, Source.SOURCE_OTA)

        private val TELEPHONY_PROCESSES: Set<ProcessCrash.Process> = setOf(
            ProcessCrash.Process.PROCESS_PHONE,
            ProcessCrash.Process.PROCESS_IMS,
        )

        private val TELEPHONY_PACKAGES: Set<String> = setOf(
            "com.android.phone",
            "com.android.ims",
            "com.android.ims.rcsservice",
        )

        private val REQUIRES: Set<CapabilityId> = setOf(
            CapabilityId("obs.cell.serving"),
            CapabilityId("ctx.journal"),
        )

        /**
         * The same-cell key of [cell]: the network and cell ID when the cell ID is valid, else the
         * network, ARFCN, PCI and TAC when all three are known, else null.
         */
        internal fun matchKeyOf(cell: CellKey): String? {
            val net = when (cell.net_type) {
                NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA -> "nr"
                NetType.NET_TYPE_LTE -> "lte"
                NetType.NET_TYPE_UMTS -> "umts"
                NetType.NET_TYPE_GSM -> "gsm"
                else -> return null
            }
            if (hasValidCellId(cell) &&
                hasValidPlmn(cell.mcc, cell.mnc) &&
                cell.cell_id.toString().length <= MAX_CID_DIGITS) {
                return "id:$net:${cell.mcc}-${cell.mnc}:${cell.cell_id}"
            }
            val arfcn = cell.arfcn ?: return null
            val pci = cell.pci ?: return null
            if (arfcn < 0 || pci < 0 || cell.tac_or_lac <= 0) return null
            return "local:$net:$arfcn:$pci:${cell.tac_or_lac}"
        }

        private fun encodeCell(cell: CellKey): ByteArray = try {
            CellKey.ADAPTER.encode(cell).takeIf { it.size <= 256 } ?: ByteArray(0)
        } catch (_: Exception) {
            ByteArray(0)
        }

        private fun decodeCell(bytes: ByteArray): CellKey? = if (bytes.isEmpty()) {
            null
        } else {
            try {
                CellKey.ADAPTER.decode(bytes)
            } catch (_: Exception) {
                null
            }
        }
    }
}
