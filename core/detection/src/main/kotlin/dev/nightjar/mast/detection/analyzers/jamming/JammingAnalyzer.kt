package dev.nightjar.mast.detection.analyzers.jamming

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.service.detection.IncidentFeed
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.addOpenTxn
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.clusterKeyOf
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.openTxnActive
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingAdd
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RrcEventObserved
import java.util.Optional
import javax.inject.Inject
import javax.inject.Provider

/**
 * Finds a loss of service that the signal history does not explain.
 *
 * - [REASON_NO_SERVICE]: the SIM is out of service (no service or searching) for [LOSS_NS] while
 *   the median RSRP of the [HISTORY_NS] before the loss was good: at least [LTE_GOOD_RSRP] dBm on
 *   LTE, at least [NR_GOOD_RSRP] dBm on NR. A missing or short history (fewer than [MIN_SAMPLES]
 *   samples) is not good. Emergency-only service is not a loss; a fall from it to no service is.
 *   A 2G or 3G serving cell has no RSRP: it clears the LTE and NR samples, so an old good LTE
 *   history never explains a loss after a move to 2G or 3G.
 * - [REASON_RLF_BURST]: [RLF_COUNT] radio link failures in [RLF_WINDOW_NS] with a good history,
 *   once a window.
 * - [REASON_SINR]: SINR at most 0 dB for [SINR_NS] while RSRP is at least [SINR_RSRP] dBm, once a
 *   period. Samples more than [MAX_SAMPLE_GAP_NS] apart start a new period.
 * - [REASON_REACH]: every SIM is out of service, also with no emergency camping, for [LOSS_NS] while
 *   an open incident with a STRONG signal is on the last serving cell. It is reported on the lane of
 *   the lowest SIM slot. Raw HIGH, class MEDIUM: it never raises a verdict alone. Without the
 *   incident feed it is never reported.
 * - No finding after a change by the user or NightJar: airplane mode or radio off, [SETTLE_NS] after
 *   a radio change, an open NightJar transaction or a NightJar enforcement event in the last
 *   [SETTLE_NS]. A loss that starts in that time is never reported.
 * - No finding after a SIM change on this SIM or a monitoring gap (a modem restart, the bridge or
 *   the app down) either: each starts the same [SETTLE_NS] time and blocks an open loss.
 * - Unknown is not a finding: an absent signal value, an unknown service state, a registration
 *   record that says no SIM is present (the user took the SIM out), and radio data below MEDIUM
 *   confidence give nothing. An unknown service state ends the open loss.
 * - The elapsed clock going back starts over.
 *
 * The incident check reads the current open incidents of the incident feed: the one input that is
 * not an event. Replay has no feed, so replay never gives [REASON_REACH].
 */
class JammingAnalyzer internal constructor(
    private val strongIncident: ((CellKey?, String) -> Boolean)?,
) : Analyzer {
    @Inject
    constructor(feed: Optional<Provider<IncidentFeed>>) : this(
        feed.orElse(null)?.let { provider ->
            { cell: CellKey?, cluster: String -> strongOpenOn(provider.get().open.value, cell, cluster) }
        },
    )

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(JammingDescriptor.YAML) }

    override fun initialState(): ByteArray = JammingState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val at = event.ts_elapsed_ns
        if (at < 0) return AnalyzerStep.unchanged(state)
        var current = JammingState.decode(state)
        if (current.lastEventNs != JammingState.NONE && at < saturatingSub(current.lastEventNs, CLOCK_BACK_NS)) {
            current = JammingState()
        }
        current = current.copy(
            lastEventNs = maxOf(current.lastEventNs, at),
            lastWallMs = if (event.ts_wall_ms > 0) event.ts_wall_ms else current.lastWallMs,
        )
        val findings = ArrayList<Finding>()
        val own = event.sim == ctx.sim.index
        val radioData = own && rank(event.confidence) >= rank(Confidence.CONFIDENCE_MEDIUM)
        event.enforcement_event?.let { current = onEnforcement(current, it, at) }
        event.radio_power_changed?.let { power ->
            if (own || event.sim == DEVICE_SIM) {
                val off = power.airplane_mode || !power.radio_on
                // A loss caused by the radio change is never reported, also after it ends.
                current = current.copy(
                    radioOff = off,
                    lastRadioChangeNs = at,
                    loss = current.loss?.copy(blocked = true),
                    sinrSinceNs = JammingState.NONE,
                    sinrSeqs = emptyList(),
                )
            }
        }
        // A SIM change by the user, or a gap in the monitoring (a modem restart, the app or the bridge
        // down), is a change of the radio state that the phone did not make by itself.
        if ((event.sim_changed != null && (own || event.sim == DEVICE_SIM)) || event.monitoring_gap != null) {
            current = settle(current, at)
        }
        event.registration_state?.let { reg ->
            if (own) current = onRegistration(current, reg.state, radioData && reg.sim_present, event.seq, at)
        }
        event.cell_observed?.let { cell ->
            if (radioData && cell.serving) current = onCell(current, cell, event.seq, at, ctx, findings)
        }
        event.rrc_event_observed?.let { rrc ->
            if (radioData && rrc.kind == RrcEventObserved.Kind.KIND_RLF) {
                current = onRlf(current, event.seq, at, ctx, findings)
            }
        }
        current = checkLoss(current, at, ctx, findings)
        return AnalyzerStep(current.encode(), findings)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val current = JammingState.decode(state)
        if (nowNs < 0 || current.lastEventNs == JammingState.NONE) return AnalyzerStep.unchanged(state)
        val findings = ArrayList<Finding>()
        val next = checkLoss(current, maxOf(nowNs, current.lastEventNs), ctx, findings)
        return if (next == current) AnalyzerStep.unchanged(state) else AnalyzerStep(next.encode(), findings)
    }

    // The tick reports an open loss that no radio change, journal step or open transaction blocks, when
    // the loss is old enough. The time is the latest of the three ends. A radio that is off blocks it
    // until an event comes. With no SIM context only an unreported "no service" finding sets a deadline.
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? {
        val current = decodeOrNull(state) ?: return null
        val loss = current.loss ?: return null
        if (loss.blocked || current.radioOff || loss.reported || !loss.good) return null
        return lossDue(current, loss)
    }

    // With the lane context, the reach finding ("every SIM lost service") also sets a deadline on the
    // lower-index lane while it is not reported and the reach check holds now. The check reads the
    // other SIM registration: the scheduler wakes this lane when that registration changes.
    override fun nextDeadlineNs(ctx: SimContext, state: ByteArray, nowNs: Long): Long? {
        val current = decodeOrNull(state) ?: return null
        val loss = current.loss ?: return null
        if (loss.blocked || current.radioOff) return null
        val noService = !loss.reported && loss.good
        val reach = !loss.reachReported && reachLost(current, ctx)
        if (!noService && !reach) return null
        return lossDue(current, loss)
    }

    private fun decodeOrNull(state: ByteArray): JammingState? = try {
        JammingState.decode(state)
    } catch (e: Exception) {
        null
    }

    private fun lossDue(current: JammingState, loss: Loss): Long {
        var due = saturatingAdd(loss.startNs, LOSS_NS)
        if (current.lastRadioChangeNs != JammingState.NONE) {
            due = maxOf(due, saturatingAdd(current.lastRadioChangeNs, SETTLE_NS + 1))
        }
        if (current.lastJournalNs != JammingState.NONE) {
            due = maxOf(due, saturatingAdd(current.lastJournalNs, SETTLE_NS + 1))
            if (current.openTxns.isNotEmpty()) {
                due = maxOf(due, saturatingAdd(current.lastJournalNs, AnalyzerSupport.OPEN_TXN_MAX_AGE_NS + 1))
            }
        }
        return due
    }

    /**
     * Starts the settle time at [at]: an open loss is never reported, and the burst and SINR counters
     * start over, because their samples came from before the change.
     */
    private fun settle(state: JammingState, at: Long): JammingState = state.copy(
        lastRadioChangeNs = at,
        loss = state.loss?.copy(blocked = true),
        sinrSinceNs = JammingState.NONE,
        sinrSeqs = emptyList(),
        sinrLastNs = JammingState.NONE,
        rlfNs = emptyList(),
        rlfSeqs = emptyList(),
    )

    private fun onEnforcement(state: JammingState, step: EnforcementEvent, at: Long): JammingState = when (step.phase) {
        // Drift is a change that NightJar found, not one that NightJar made.
        EnforcementEvent.Phase.PHASE_DRIFT -> state
        EnforcementEvent.Phase.PHASE_COMMITTED,
        EnforcementEvent.Phase.PHASE_ABORTED,
        EnforcementEvent.Phase.PHASE_FAILED,
        EnforcementEvent.Phase.PHASE_REVERTED,
        -> state.copy(
            openTxns = state.openTxns - step.txn_id,
            lastJournalNs = at,
            loss = state.loss?.copy(blocked = true),
        )
        else -> state.copy(
            openTxns = addOpenTxn(state.openTxns, step.txn_id, MAX_OPEN_TXNS),
            lastJournalNs = at,
            loss = state.loss?.copy(blocked = true),
        )
    }

    private fun onRegistration(
        state: JammingState,
        reg: RegistrationState.State,
        known: Boolean,
        seq: Long,
        at: Long,
    ): JammingState {
        if (!known || reg == RegistrationState.State.STATE_UNSPECIFIED) return state.copy(loss = null)
        if (reg !in NO_SERVICE_STATES) return state.copy(loss = null)
        if (state.loss != null) return state
        val history = history(state.samples, at)
        val loss = Loss(
            startNs = at,
            startSeq = seq,
            medianRsrp = history.median,
            good = history.good,
            evidence = history.seqs,
            blocked = suppressed(state, at),
        )
        return state.copy(loss = loss, sinrSinceNs = JammingState.NONE, sinrSeqs = emptyList(), sinrReported = false)
    }

    private fun onCell(
        state: JammingState,
        cell: CellObserved,
        seq: Long,
        at: Long,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): JammingState {
        val key = cell.cell
        val withCell = if (key != null && clusterKeyOf(key) != null) state.copy(lastCell = encodeCell(key)) else state
        val nr = when (key?.net_type) {
            NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA -> true
            NetType.NET_TYPE_LTE -> false
            // RSRP has no meaning on other network types. A serving cell of such a type (2G or 3G)
            // makes the LTE and NR samples stale: they say nothing about the signal now. Clear them
            // and the SINR run, so a later loss is not read as a loss with a good signal.
            NetType.NET_TYPE_GSM, NetType.NET_TYPE_UMTS -> return withCell.copy(
                samples = emptyList(),
                sinrSinceNs = JammingState.NONE,
                sinrSeqs = emptyList(),
                sinrLastNs = JammingState.NONE,
                sinrReported = false,
            )
            // An unknown type, Wi-Fi calling or a satellite cell says nothing about the cellular
            // signal: the samples stay as they are.
            else -> return withCell
        }
        val rsrp = cell.rsrp.takeIf { it in MIN_RSRP..MAX_RSRP } ?: JammingState.ABSENT
        val sinr = cell.sinr.takeIf { it in MIN_SINR..MAX_SINR } ?: JammingState.ABSENT
        if (rsrp == JammingState.ABSENT && sinr == JammingState.ABSENT) return withCell
        val kept = (withCell.samples + Sample(seq, at, rsrp, sinr, nr))
            .filter { saturatingSub(at, it.tsNs) <= HISTORY_NS }
        val overflow = (kept.size - MAX_SAMPLES).coerceAtLeast(0)
        var next = withCell.copy(
            samples = kept.drop(overflow),
            droppedSamples = saturatingAdd(withCell.droppedSamples, overflow.toLong()),
        )

        val low = rsrp != JammingState.ABSENT &&
            sinr != JammingState.ABSENT &&
            rsrp >= SINR_RSRP &&
            sinr <= SINR_MAX_DB &&
            next.loss == null
        if (!low) return next.copy(
            sinrSinceNs = JammingState.NONE,
            sinrSeqs = emptyList(),
            sinrLastNs = JammingState.NONE,
            sinrReported = false,
        )
        val continues = next.sinrSinceNs != JammingState.NONE && next.sinrLastNs != JammingState.NONE &&
            saturatingSub(at, next.sinrLastNs) in 0..MAX_SAMPLE_GAP_NS
        next = if (continues) {
            next.copy(sinrSeqs = (next.sinrSeqs + seq).takeLast(MAX_EVIDENCE), sinrLastNs = at)
        } else {
            next.copy(sinrSinceNs = at, sinrSeqs = listOf(seq), sinrLastNs = at, sinrReported = false)
        }
        val length = saturatingSub(at, next.sinrSinceNs)
        if (length >= SINR_NS && !next.sinrReported && !suppressed(next, at)) {
            val seconds = length / NS_PER_SECOND
            findings += finding(
                REASON_SINR, RawSeverity.LOW, next.sinrSeqs, at, next, ctx,
                tags = listOf(TAG_SINR_S + seconds, TAG_RSRP + rsrp, TAG_SINR + sinr),
                formatArgs = listOf(FindingFormatArg.Count(seconds)),
            )
            next = next.copy(sinrReported = true)
        }
        return next
    }

    private fun onRlf(
        state: JammingState,
        seq: Long,
        at: Long,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): JammingState {
        val pairs = (state.rlfNs.zip(state.rlfSeqs) + (at to seq))
            .filter { saturatingSub(at, it.first) in 0..RLF_WINDOW_NS }.takeLast(MAX_EVIDENCE)
        var next = state.copy(rlfNs = pairs.map { it.first }, rlfSeqs = pairs.map { it.second })
        val history = history(next.samples, at)
        val due = pairs.size >= RLF_COUNT && history.good && !suppressed(next, at) &&
            (next.lastRlfReportNs == JammingState.NONE || saturatingSub(at, next.lastRlfReportNs) !in 0..RLF_WINDOW_NS)
        if (due) {
            findings += finding(
                REASON_RLF_BURST, RawSeverity.LOW, (pairs.map { it.second } + history.seqs).distinct(), at, next, ctx,
                tags = listOf(TAG_RLF_COUNT + pairs.size, TAG_RSRP_MEDIAN + history.median),
            )
            next = next.copy(lastRlfReportNs = at)
        }
        return next
    }

    /** Reports the open loss when it lasted long enough. */
    private fun checkLoss(
        state: JammingState,
        at: Long,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): JammingState {
        val loss = state.loss ?: return state
        if (loss.blocked || saturatingSub(at, loss.startNs) < LOSS_NS || suppressed(state, at)) return state
        var next = loss
        val lengthS = saturatingSub(at, loss.startNs) / NS_PER_SECOND
        val evidence = (listOf(loss.startSeq) + loss.evidence).distinct()
        if (!loss.reported && loss.good) {
            findings += finding(
                REASON_NO_SERVICE, RawSeverity.LOW, evidence, loss.startNs, state, ctx,
                tags = listOf(TAG_RSRP_MEDIAN + loss.medianRsrp, TAG_LOSS_S + lengthS),
            )
            next = next.copy(reported = true)
        }
        if (!loss.reachReported && reachLost(state, ctx)) {
            findings += finding(
                REASON_REACH, RawSeverity.HIGH, evidence, loss.startNs, state, ctx,
                tags = listOf(TAG_LOSS_S + lengthS, TAG_ALL_SIMS),
            )
            next = next.copy(reachReported = true)
        }
        return if (next == loss) state else state.copy(loss = next)
    }

    private fun reachLost(state: JammingState, ctx: SimContext): Boolean {
        val other = ctx.otherSim
        if (other != null) {
            if (ctx.sim.index > other.sim.index) return false
            if (other.registrationState !in NO_SERVICE_STATES) return false
        }
        val check = strongIncident ?: return false
        val cell = decodeCell(state.lastCell) ?: ctx.cellKey
        val cluster = clusterKeyOf(cell) ?: return false
        return try {
            check(cell, cluster)
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun suppressed(state: JammingState, at: Long): Boolean =
        state.radioOff ||
            (state.lastRadioChangeNs != JammingState.NONE &&
                saturatingSub(at, state.lastRadioChangeNs) in -CLOCK_SKEW_NS..SETTLE_NS) ||
            (state.lastJournalNs != JammingState.NONE &&
                saturatingSub(at, state.lastJournalNs) in -CLOCK_SKEW_NS..SETTLE_NS) ||
            openTxnActive(state.openTxns, state.lastJournalNs, JammingState.NONE, at)

    private class History(val median: Int, val good: Boolean, val seqs: List<Long>)

    /** The RSRP history of the [HISTORY_NS] before [at]. */
    private fun history(samples: List<Sample>, at: Long): History {
        val window = samples.filter { it.rsrp != JammingState.ABSENT && saturatingSub(at, it.tsNs) in 0..HISTORY_NS }
        if (window.size < MIN_SAMPLES) return History(
            JammingState.ABSENT,
            false,
            window.map { it.seq }.takeLast(MAX_EVIDENCE),
        )
        val sorted = window.map { it.rsrp }.sorted()
        val median = sorted[sorted.size / 2]
        // A mixed history uses the stricter LTE threshold.
        val threshold = if (window.all { it.nr }) NR_GOOD_RSRP else LTE_GOOD_RSRP
        return History(median, median >= threshold, window.map { it.seq }.takeLast(MAX_EVIDENCE))
    }

    private fun finding(
        reason: String,
        raw: RawSeverity,
        evidence: List<Long>,
        at: Long,
        state: JammingState,
        ctx: SimContext,
        tags: List<String>,
        formatArgs: List<FindingFormatArg> = emptyList(),
    ): Finding {
        val cell = decodeCell(state.lastCell) ?: ctx.cellKey
        val wall = if (state.lastWallMs > 0 && state.lastEventNs != JammingState.NONE) {
            (state.lastWallMs - saturatingSub(state.lastEventNs, at) / NS_PER_MS).coerceAtLeast(0L)
        } else {
            0L
        }
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = raw,
            signalClass = SignalClass.MEDIUM,
            incidentType = IncidentType.SERVICE_DROPPED,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = "$ID.$reason",
            tags = tags,
            clusterKey = clusterKeyOf(cell) ?: Finding.NO_CLUSTER,
            evidenceSeqs = evidence,
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            cellKey = cell,
            tsElapsedNs = at,
            tsEpochMs = wall,
            formatArgs = formatArgs,
        )
    }

    companion object {
        const val ID: String = "jamming"
        const val VERSION: Int = 5

        const val REASON_NO_SERVICE: String = "no_service_good_signal"
        const val REASON_RLF_BURST: String = "rlf_burst"
        const val REASON_SINR: String = "sinr_collapse_high_rsrp"
        const val REASON_REACH: String = "all_sims_lost_service_suspect_cell"

        /** Every reason, in the order of the descriptor. */
        val REASONS: List<String> = listOf(REASON_NO_SERVICE, REASON_RLF_BURST, REASON_SINR, REASON_REACH)

        const val TAG_RSRP_MEDIAN: String = "rsrp_median_dbm:"
        const val TAG_RSRP: String = "rsrp_dbm:"
        const val TAG_SINR: String = "sinr_db:"
        const val TAG_LOSS_S: String = "loss_s:"
        const val TAG_SINR_S: String = "sinr_low_s:"
        const val TAG_RLF_COUNT: String = "rlf_count:"
        const val TAG_ALL_SIMS: String = "all_sims_no_service"

        const val HISTORY_NS: Long = 60_000_000_000L
        const val LOSS_NS: Long = 15_000_000_000L
        const val LTE_GOOD_RSRP: Int = -100
        const val NR_GOOD_RSRP: Int = -105
        const val MIN_SAMPLES: Int = 3
        const val RLF_COUNT: Int = 3
        const val RLF_WINDOW_NS: Long = 300_000_000_000L
        const val SINR_NS: Long = 10_000_000_000L
        const val SINR_RSRP: Int = -95
        const val SINR_MAX_DB: Int = 0
        const val MAX_SAMPLE_GAP_NS: Long = 5_000_000_000L

        /** No finding this long after a radio change or a NightJar action: 2 minutes. */
        const val SETTLE_NS: Long = 120_000_000_000L

        internal const val MAX_SAMPLES: Int = 240
        private const val MAX_EVIDENCE: Int = 16
        private const val MAX_OPEN_TXNS: Int = 16
        private const val DEVICE_SIM: Int = -1
        private const val MIN_RSRP: Int = -156
        private const val MAX_RSRP: Int = -31
        private const val MIN_SINR: Int = -30
        private const val MAX_SINR: Int = 50
        private const val NS_PER_SECOND: Long = 1_000_000_000L
        private const val NS_PER_MS: Long = 1_000_000L
        private const val CLOCK_BACK_NS: Long = 60_000_000_000L
        private const val CLOCK_SKEW_NS: Long = 5_000_000_000L

        /** Out of service: no normal service and no emergency camping. */
        private val NO_SERVICE_STATES: Set<RegistrationState.State?> = setOf(
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_SEARCHING,
        )

        private val REQUIRES: Set<CapabilityId> = setOf(
            CapabilityId("obs.reg.state"),
            CapabilityId("obs.cell.signal"),
            CapabilityId("obs.cell.serving"),
            CapabilityId("obs.radio.power"),
            CapabilityId("ctx.journal"),
        )

        /**
         * True when one of [incidents] is open, holds a STRONG signal, and is
         * on [cluster]: a signal with that cluster key or a cell with that key.
         */
        internal fun strongOpenOn(incidents: List<Incident>, cell: CellKey?, cluster: String): Boolean {
            if (cluster == Finding.NO_CLUSTER) return false
            return incidents.any { incident ->
                incident.open &&
                    incident.signals.any { it.signalClass == SignalClass.STRONG } &&
                    (incident.signals.any { it.clusterKey == cluster } ||
                        incident.cells.any { clusterKeyOf(it) == cluster } ||
                        (cell != null && cell in incident.cells))
            }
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
