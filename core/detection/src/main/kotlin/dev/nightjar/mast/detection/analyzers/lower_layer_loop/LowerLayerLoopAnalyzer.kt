package dev.nightjar.mast.detection.analyzers.lower_layer_loop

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
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryAnalyzer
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
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.RrcEventObserved
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Finds radio-layer loops on one cell while the signal is good, and timing advance jumps while the
 * phone does not move.
 *
 * - [REASON_SI]: more than [SI_FACTOR] times the usual system information re-acquisitions of the
 *   serving cell in [SI_WINDOW_NS], and at least [SI_MIN_COUNT]. The usual rate is the median
 *   5-minute rate of that cell over the earlier days of the last 7 days. It needs at least
 *   [SI_MIN_DAYS] earlier days with at least [SI_MIN_SERVING_NS] of serving time; the day of the
 *   check never counts. A day is a wall-clock day, so these daily counts are history
 *   ([HistoryAnalyzer]): they are saved apart from the checkpoint and survive a restart of the
 *   phone. This
 *   history is the learning period of the reason, so its finding is not rate based and the
 *   learning cap of the baseline engine does not hold it.
 * - [REASON_LOOP]: at least [RACH_COUNT] random access failures in [LOOP_WINDOW_NS] on one cell
 *   (radio link failures are not counted: the jamming detector reports a burst of them), while the median RSRP of that cell in the window is
 *   good: at least [LTE_GOOD_RSRP] dBm on LTE, [NR_GOOD_RSRP] dBm on NR, with [MIN_SAMPLES]
 *   samples.
 * - [REASON_TA]: the timing advance of the same serving cell changes by at least [TA_JUMP_STEPS]
 *   within [TA_WINDOW_NS] while the phone is stationary. Only LTE and GSM report a timing advance;
 *   on other network types the part is [TaPart.NOT_MEASURED].
 * - Each reason is reported once per window.
 * - No finding after a change by the user or NightJar: airplane mode or radio off, [SETTLE_NS]
 *   after a radio change, an open NightJar transaction or a NightJar enforcement event in the last
 *   [SETTLE_NS].
 * - No finding after a modem restart, a modem crash or a monitoring gap either: it starts the same
 *   [SETTLE_NS] time, and the signal, failure, switch, re-acquisition and timing windows start over.
 *   The daily history stays.
 * - Unknown is not a finding: radio data below MEDIUM confidence, an absent value or a cell with
 *   no key give nothing. The elapsed clock going back clears the windows, not the daily history.
 *
 * Motion: the satellite fixes of the last [MOTION_WINDOW_NS] give the speed. Stationary below
 * [STATIONARY_MPS], moving at [MOVING_MPS] or faster, else unknown.
 */
class LowerLayerLoopAnalyzer @Inject constructor() : Analyzer, HistoryAnalyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(LowerLayerLoopDescriptor.YAML) }

    override fun initialState(): ByteArray = LowerLayerLoopState().encode()

    override val historyVersion: Int = HISTORY_VERSION

    override fun exportHistory(state: ByteArray): ByteArray? = historyOf(state)

    override fun importHistory(history: ByteArray): ByteArray? = historyOf(history)

    // The history is a state with no machine state, so one function reads both. A state that does
    // not parse decodes to an empty state, which has no daily counts: that gives null.
    private fun historyOf(bytes: ByteArray): ByteArray? =
        LowerLayerLoopState.decode(bytes).takeIf { it.siDays.isNotEmpty() }?.historyOnly()?.encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val at = event.ts_elapsed_ns
        if (at < 0) return AnalyzerStep.unchanged(state)
        var current = LowerLayerLoopState.decode(state)
        if (current.lastEventNs != LowerLayerLoopState.NONE && at < saturatingSub(current.lastEventNs, CLOCK_BACK_NS)) {
            current = LowerLayerLoopState(siDays = current.siDays)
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
                current = current.copy(radioOff = power.airplane_mode || !power.radio_on, lastRadioChangeNs = at)
            }
        }
        // A modem restart or crash, or a gap in the monitoring, is a change that the network did not make:
        // the failures after it come from the restart. The settle time starts and the windows start over.
        if (event.modem_crash != null || event.monitoring_gap != null) {
            current = current.copy(
                lastRadioChangeNs = at,
                servingSinceNs = LowerLayerLoopState.NONE,
                rsrp = emptyList(),
                rach = emptyList(),
                rlf = emptyList(),
                si = emptyList(),
                ta = null,
            )
        }
        event.position_observed?.let { fix ->
            if (rank(event.confidence) >= rank(Confidence.CONFIDENCE_MEDIUM)) current = onFix(current, fix, at)
        }
        event.cell_observed?.let { cell ->
            if (radioData && cell.serving) current = onCell(current, cell, event.seq, at, ctx, findings)
        }
        event.rrc_event_observed?.let { rrc ->
            if (radioData) current = onRrc(current, rrc, event.seq, at, ctx, findings)
        }
        return AnalyzerStep(current.encode(), findings)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** The tick keeps the state as it is, so only an event has work. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun onEnforcement(state: LowerLayerLoopState, step: EnforcementEvent, at: Long): LowerLayerLoopState =
        when (step.phase) {
            // Drift is a change that NightJar found, not one that NightJar made.
            EnforcementEvent.Phase.PHASE_DRIFT -> state
            EnforcementEvent.Phase.PHASE_COMMITTED,
            EnforcementEvent.Phase.PHASE_ABORTED,
            EnforcementEvent.Phase.PHASE_FAILED,
            EnforcementEvent.Phase.PHASE_REVERTED,
            -> state.copy(openTxns = state.openTxns - step.txn_id, lastJournalNs = at)
            else -> state.copy(openTxns = addOpenTxn(state.openTxns, step.txn_id, MAX_OPEN_TXNS), lastJournalNs = at)
        }

    private fun onFix(state: LowerLayerLoopState, fix: PositionObserved, at: Long): LowerLayerLoopState {
        val usable = fix.valid &&
            fix.provider == PositionObserved.Provider.PROVIDER_GNSS &&
            fix.accuracy_m in 1..MAX_FIX_ACCURACY_M &&
            fix.lat_e7 in -MAX_LAT_E7..MAX_LAT_E7 &&
            fix.lon_e7 in -MAX_LON_E7..MAX_LON_E7
        if (!usable) return state
        val kept = (state.fixes + Fix(at, fix.lat_e7, fix.lon_e7))
            .filter { saturatingSub(at, it.tsNs) in 0..FIX_KEEP_NS }
            .takeLast(LowerLayerLoopState.MAX_LIST)
        return state.copy(fixes = kept)
    }

    private fun onCell(
        state: LowerLayerLoopState,
        cell: CellObserved,
        seq: Long,
        at: Long,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): LowerLayerLoopState {
        val key = cell.cell ?: return state
        val cluster = clusterKeyOf(key) ?: return state
        var next = serve(state, key, cluster, at)
        val nr = key.net_type == NetType.NET_TYPE_NR_SA || key.net_type == NetType.NET_TYPE_NR_NSA
        val rsrp = cell.rsrp.takeIf { it in MIN_RSRP..MAX_RSRP }
        if (rsrp != null && (nr || key.net_type == NetType.NET_TYPE_LTE)) {
            val kept = (next.rsrp + RsrpSample(seq, at, cluster, rsrp, nr))
                .filter { saturatingSub(at, it.tsNs) in 0..LOOP_WINDOW_NS }
                .takeLast(LowerLayerLoopState.MAX_LIST)
            next = next.copy(rsrp = kept)
        }
        val ta = cell.timing_advance
        if (taPart(key.net_type, ta) == TaPart.MEASURED && ta != null) {
            next = onTa(next, cluster, ta, seq, at, ctx, findings)
        }
        return next
    }

    /** Makes [key] the serving cell and adds the serving time of the previous cell to its day. */
    private fun serve(state: LowerLayerLoopState, key: CellKey, cluster: String, at: Long): LowerLayerLoopState {
        val taCapable = key.net_type == NetType.NET_TYPE_LTE || key.net_type == NetType.NET_TYPE_GSM
        val nr = key.net_type == NetType.NET_TYPE_NR_SA || key.net_type == NetType.NET_TYPE_NR_NSA
        if (state.cell == cluster) {
            val withTime = addServingTime(state, at)
            return withTime.copy(cellNr = nr, cellTaCapable = taCapable)
        }
        val closed = addServingTime(state, at)
        return closed.copy(
            cell = cluster,
            cellBytes = encodeCell(key),
            cellNr = nr,
            cellTaCapable = taCapable,
            servingSinceNs = at,
            // A timing advance belongs to one cell.
            ta = null,
        )
    }

    /** Adds the serving time since the last count to the day of the serving cell. */
    private fun addServingTime(state: LowerLayerLoopState, at: Long): LowerLayerLoopState {
        val since = state.servingSinceNs
        if (state.cell.isEmpty() || since == LowerLayerLoopState.NONE) return state.copy(servingSinceNs = at)
        val gap = saturatingSub(at, since)
        // A long gap without a sample is not serving time: the phone may have been off.
        val served = if (gap in 0..MAX_SERVING_GAP_NS) gap else 0L
        val day = dayOf(state.lastWallMs) ?: return state.copy(servingSinceNs = at)
        return state.copy(siDays = addToDay(state.siDays, state.cell, day, 0, served), servingSinceNs = at)
    }

    private fun onRrc(
        state: LowerLayerLoopState,
        rrc: RrcEventObserved,
        seq: Long,
        at: Long,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): LowerLayerLoopState {
        val cell = state.cell.ifEmpty { clusterKeyOf(ctx.cellKey) } ?: return state
        val event = CellEvent(seq, at, cell)
        return when (rrc.kind) {
            RrcEventObserved.Kind.KIND_RACH_FAILURE -> {
                val next = state.copy(rach = window(state.rach + event, at, LOOP_WINDOW_NS))
                checkLoop(next, cell, at, ctx, findings)
            }
            RrcEventObserved.Kind.KIND_SI_REACQUIRE -> onSi(state, event, at, ctx, findings)
            RrcEventObserved.Kind.KIND_TA_COMMAND -> {
                val value = rrc.ta_value
                val net = rrc.net_type
                if (value != null && state.cell == cell && taPart(net, value) == TaPart.MEASURED) {
                    onTa(state, cell, value, seq, at, ctx, findings)
                } else {
                    state
                }
            }
            else -> state
        }
    }

    private fun checkLoop(
        state: LowerLayerLoopState,
        cell: String,
        at: Long,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): LowerLayerLoopState {
        val rach = state.rach.filter { it.cell == cell }
        if (rach.size < RACH_COUNT) return state
        val median = goodMedian(state.rsrp.filter { it.cell == cell && saturatingSub(at, it.tsNs) in 0..LOOP_WINDOW_NS }) ?: return state
        if (suppressed(state, at) || !fresh(state.lastLoopReportNs, at, LOOP_WINDOW_NS)) return state
        findings += finding(
            REASON_LOOP, SignalClass.MEDIUM, IncidentType.SERVICE_DROPPED,
            rach.sortedBy { it.tsNs }.map { it.seq }, at, state, ctx,
            listOf(TAG_RACH_COUNT + rach.size, TAG_RSRP_MEDIAN + median),
        )
        return state.copy(lastLoopReportNs = at)
    }

    /** The median RSRP of [samples] when it is good, else null. */
    private fun goodMedian(samples: List<RsrpSample>): Int? {
        if (samples.size < MIN_SAMPLES) return null
        val sorted = samples.map { it.rsrp }.sorted()
        val median = sorted[sorted.size / 2]
        // A mixed history uses the stricter LTE threshold.
        val threshold = if (samples.all { it.nr }) NR_GOOD_RSRP else LTE_GOOD_RSRP
        return median.takeIf { it >= threshold }
    }

    private fun onSi(
        state: LowerLayerLoopState,
        event: CellEvent,
        at: Long,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): LowerLayerLoopState {
        val day = dayOf(state.lastWallMs)
        var next = state.copy(
            si = window(state.si + event, at, SI_WINDOW_NS),
            siDays = if (day != null) addToDay(state.siDays, event.cell, day, 1, 0L) else state.siDays,
        )
        val recent = next.si.filter { it.cell == event.cell }
        if (recent.size < SI_MIN_COUNT || day == null) return next
        val usual = usualSiRate(next.siDays[event.cell].orEmpty(), day) ?: return next
        if (recent.size <= SI_FACTOR * usual) return next
        if (suppressed(next, at) || !fresh(next.lastSiReportNs, at, SI_WINDOW_NS)) return next
        findings += finding(
            REASON_SI, SignalClass.MEDIUM, IncidentType.SERVICE_DROPPED,
            recent.map { it.seq }, at, next, ctx,
            listOf(TAG_SI_COUNT + recent.size, TAG_SI_USUAL + formatRate(usual)),
        )
        next = next.copy(lastSiReportNs = at)
        return next
    }

    private fun onTa(
        state: LowerLayerLoopState,
        cell: String,
        ta: Int,
        seq: Long,
        at: Long,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): LowerLayerLoopState {
        val previous = state.ta
        var next = state.copy(ta = TaSample(seq, at, cell, ta))
        if (previous == null || previous.cell != cell) return next
        val gap = saturatingSub(at, previous.tsNs)
        val jump = abs(ta - previous.ta)
        if (gap !in 0..TA_WINDOW_NS || jump < TA_JUMP_STEPS) return next
        if (motion(state.fixes, at) != Motion.STATIONARY) return next
        if (suppressed(next, at) || !fresh(next.lastTaReportNs, at, TA_REPORT_GAP_NS)) return next
        findings += finding(
            REASON_TA, SignalClass.WEAK, IncidentType.UNTRUSTED_TOWER,
            listOf(previous.seq, seq), at, next, ctx,
            listOf(TAG_TA_FROM + previous.ta, TAG_TA_TO + ta, TAG_STATIONARY),
        )
        next = next.copy(lastTaReportNs = at)
        return next
    }

    private fun suppressed(state: LowerLayerLoopState, at: Long): Boolean =
        state.radioOff ||
            (state.lastRadioChangeNs != LowerLayerLoopState.NONE &&
                saturatingSub(at, state.lastRadioChangeNs) in -CLOCK_SKEW_NS..SETTLE_NS) ||
            (state.lastJournalNs != LowerLayerLoopState.NONE &&
                saturatingSub(at, state.lastJournalNs) in -CLOCK_SKEW_NS..SETTLE_NS) ||
            openTxnActive(state.openTxns, state.lastJournalNs, LowerLayerLoopState.NONE, at)

    private fun finding(
        reason: String,
        signalClass: SignalClass,
        incidentType: IncidentType,
        evidence: List<Long>,
        at: Long,
        state: LowerLayerLoopState,
        ctx: SimContext,
        tags: List<String>,
    ): Finding {
        val cell = decodeCell(state.cellBytes) ?: ctx.cellKey
        val wall = if (state.lastWallMs > 0 && state.lastEventNs != LowerLayerLoopState.NONE) {
            (state.lastWallMs - saturatingSub(state.lastEventNs, at) / NS_PER_MS).coerceAtLeast(0L)
        } else {
            0L
        }
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.LOW,
            signalClass = signalClass,
            incidentType = incidentType,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = "$ID.$reason",
            tags = tags,
            clusterKey = clusterKeyOf(cell) ?: Finding.NO_CLUSTER,
            evidenceSeqs = evidence.distinct().takeLast(MAX_EVIDENCE),
            gatesEvaluated = emptyList(),
            // Not rate based: no reason uses the baseline engine. The re-acquisition reason has its
            // own learning period (the 7-day per-cell history and the wait for SI_MIN_DAYS), so the
            // learning cap of the baseline engine, which has no data for it, would hold it forever.
            rateBased = false,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            cellKey = cell,
            tsElapsedNs = at,
            tsEpochMs = wall,
        )
    }

    /** Whether the timing advance part can measure a cell. */
    enum class TaPart {
        /** LTE or GSM with a timing advance in range. */
        MEASURED,

        /** No timing advance: NR (absent or the maximum value), other network types, or no value. */
        NOT_MEASURED,
    }

    /** The motion state from the satellite fixes. */
    enum class Motion { STATIONARY, MOVING, UNKNOWN }

    companion object {
        const val ID: String = "lower_layer_loop"
        const val VERSION: Int = 6

        /** The version of the history bytes. */
        const val HISTORY_VERSION: Int = 1

        const val REASON_SI: String = "si_reacq_loop"
        const val REASON_LOOP: String = "rach_rlf_loop"
        const val REASON_TA: String = "ta_jump_no_motion"

        /** Every reason, in the order of the descriptor. */
        val REASONS: List<String> = listOf(REASON_SI, REASON_LOOP, REASON_TA)

        const val TAG_RACH_COUNT: String = "rach_failures:"
        const val TAG_RSRP_MEDIAN: String = "rsrp_median_dbm:"
        const val TAG_SI_COUNT: String = "si_reacq_5min:"
        const val TAG_SI_USUAL: String = "si_usual_5min:"
        const val TAG_TA_FROM: String = "ta_from:"
        const val TAG_TA_TO: String = "ta_to:"
        const val TAG_STATIONARY: String = "stationary"

        const val LOOP_WINDOW_NS: Long = 300_000_000_000L
        const val RACH_COUNT: Int = 5
        const val LTE_GOOD_RSRP: Int = -100
        const val NR_GOOD_RSRP: Int = -105
        const val MIN_SAMPLES: Int = 3

        const val SI_WINDOW_NS: Long = 300_000_000_000L
        const val SI_FACTOR: Int = 10
        const val SI_MIN_COUNT: Int = 5
        const val SI_MIN_DAYS: Int = 3
        const val SI_HISTORY_DAYS: Int = 7

        /** A day counts for the usual rate with at least 30 minutes of serving time. */
        const val SI_MIN_SERVING_NS: Long = 1_800_000_000_000L

        const val TA_JUMP_STEPS: Int = 10
        const val TA_WINDOW_NS: Long = 5_000_000_000L
        const val TA_REPORT_GAP_NS: Long = 60_000_000_000L

        const val MOTION_WINDOW_NS: Long = 30_000_000_000L
        const val STATIONARY_MPS: Double = 1.0
        const val MOVING_MPS: Double = 3.0

        /** No finding this long after a radio change or a NightJar action: 2 minutes. */
        const val SETTLE_NS: Long = 120_000_000_000L

        /** The largest timing advance: LTE (TS 36.213, 0 to 1282) and GSM (0 to 63). */
        private const val MAX_TA_LTE: Int = 1282
        private const val MAX_TA_GSM: Int = 63

        private const val MAX_EVIDENCE: Int = 16
        private const val MAX_OPEN_TXNS: Int = 16
        private const val DEVICE_SIM: Int = -1
        private const val MIN_RSRP: Int = -156
        private const val MAX_RSRP: Int = -31
        private const val MAX_FIX_ACCURACY_M: Int = 50
        private const val MAX_LAT_E7: Int = 900_000_000
        private const val MAX_LON_E7: Int = 1_800_000_000
        private const val FIX_KEEP_NS: Long = 60_000_000_000L
        private const val MIN_MOTION_SPAN_NS: Long = 2_000_000_000L
        private const val MAX_SERVING_GAP_NS: Long = 600_000_000_000L
        private const val NS_PER_SECOND: Double = 1_000_000_000.0
        private const val NS_PER_MS: Long = 1_000_000L
        private const val MS_PER_DAY: Long = 86_400_000L
        private const val FIVE_MIN_NS: Double = 300_000_000_000.0
        private const val CLOCK_BACK_NS: Long = 60_000_000_000L
        private const val CLOCK_SKEW_NS: Long = 5_000_000_000L
        private const val EARTH_RADIUS_M: Double = 6_371_000.0
        private const val E7: Double = 10_000_000.0

        private val REQUIRES: Set<CapabilityId> = setOf(
            CapabilityId("obs.cell.serving"),
            CapabilityId("obs.cell.signal"),
        )

        /** The timing advance part for a cell of [netType] with the timing advance [ta]. */
        fun taPart(netType: NetType?, ta: Int?): TaPart {
            val max = when (netType) {
                NetType.NET_TYPE_LTE -> MAX_TA_LTE
                NetType.NET_TYPE_GSM -> MAX_TA_GSM
                else -> return TaPart.NOT_MEASURED
            }
            return if (ta != null && ta in 0..max) TaPart.MEASURED else TaPart.NOT_MEASURED
        }

        /**
         * The motion at [at] from [fixes]: the speed between the oldest and the newest fix of the
         * last [MOTION_WINDOW_NS]. The newest fix must be at most [MOTION_WINDOW_NS] old and the
         * two fixes at least 2 s apart.
         */
        internal fun motion(fixes: List<Fix>, at: Long): Motion {
            val recent = fixes.filter { saturatingSub(at, it.tsNs) in 0..MOTION_WINDOW_NS }
            if (recent.size < 2) return Motion.UNKNOWN
            val first = recent.first()
            val last = recent.last()
            val span = saturatingSub(last.tsNs, first.tsNs)
            if (span < MIN_MOTION_SPAN_NS) return Motion.UNKNOWN
            val speed = distanceM(first, last) / (span / NS_PER_SECOND)
            return when {
                speed < STATIONARY_MPS -> Motion.STATIONARY
                speed >= MOVING_MPS -> Motion.MOVING
                else -> Motion.UNKNOWN
            }
        }

        /** The great-circle distance between two fixes in metres. */
        internal fun distanceM(a: Fix, b: Fix): Double {
            val lat1 = Math.toRadians(a.latE7 / E7)
            val lat2 = Math.toRadians(b.latE7 / E7)
            val dLat = lat2 - lat1
            val dLon = Math.toRadians((b.lonE7 - a.lonE7) / E7)
            val h = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
            return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(h)))
        }

        /**
         * The usual 5-minute re-acquisition rate of a cell: the median over the days of [days]
         * before [today] and within [SI_HISTORY_DAYS], that have at least [SI_MIN_SERVING_NS] of
         * serving time. Null with fewer than [SI_MIN_DAYS] such days.
         */
        internal fun usualSiRate(days: List<SiDay>, today: Long): Double? {
            val rates = days
                .filter { it.day < today && today - it.day <= SI_HISTORY_DAYS && it.servingNs >= SI_MIN_SERVING_NS }
                .map { it.count * FIVE_MIN_NS / it.servingNs }
                .sorted()
            if (rates.size < SI_MIN_DAYS) return null
            val mid = rates.size / 2
            return if (rates.size % 2 == 1) rates[mid] else (rates[mid - 1] + rates[mid]) / 2
        }

        /** [days] of every cell with [count] and [servingNs] added to [cell] on [day]. Bounded. */
        internal fun addToDay(
            days: Map<String, List<SiDay>>,
            cell: String,
            day: Long,
            count: Int,
            servingNs: Long,
        ): Map<String, List<SiDay>> {
            val old = days[cell].orEmpty()
            val today = old.firstOrNull { it.day == day } ?: SiDay(day, 0, 0L)
            val updated = today.copy(
                count = if (today.count > Int.MAX_VALUE - count) Int.MAX_VALUE else today.count + count,
                servingNs = saturatingAdd(today.servingNs, servingNs),
            )
            val cellDays = (old.filter { it.day != day && day - it.day <= SI_HISTORY_DAYS && it.day <= day } + updated)
                .sortedBy { it.day }
                .takeLast(LowerLayerLoopState.MAX_DAYS)
            val merged = LinkedHashMap(days)
            merged.remove(cell)
            merged[cell] = cellDays
            // The cells seen most recently stay; the oldest go first.
            while (merged.size > LowerLayerLoopState.MAX_CELLS) {
                val oldest = merged.minByOrNull { (_, list) -> list.maxOfOrNull { it.day } ?: Long.MIN_VALUE }?.key ?: break
                merged.remove(oldest)
            }
            return merged
        }

        private fun dayOf(wallMs: Long): Long? = if (wallMs > 0) wallMs / MS_PER_DAY else null

        private fun fresh(lastReportNs: Long, at: Long, window: Long): Boolean =
            lastReportNs == LowerLayerLoopState.NONE || saturatingSub(at, lastReportNs) !in 0..window

        private fun window(events: List<CellEvent>, at: Long, length: Long): List<CellEvent> =
            events.filter { saturatingSub(at, it.tsNs) in 0..length }.takeLast(LowerLayerLoopState.MAX_LIST)

        private fun formatRate(rate: Double): String = String.format(java.util.Locale.ROOT, "%.2f", rate)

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
