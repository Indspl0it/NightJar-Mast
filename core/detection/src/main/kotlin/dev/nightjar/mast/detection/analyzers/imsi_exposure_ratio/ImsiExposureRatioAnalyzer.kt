package dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.core.api.service.detection.BaselineKey
import dev.nightjar.mast.core.api.service.detection.BaselineQuery
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.RANK_HIGH
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingAdd
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EncryptedLogMeta
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.RrcEventObserved
import nightjar.contract.v1.SimChanged
import java.util.Optional
import javax.inject.Inject
import kotlin.math.roundToLong

/**
 * Finds towers that ask for the permanent identity of the SIM more often than usual for the
 * operator: the identity exposures per radio connection of the last 24 hours, against the learned
 * baseline of the SIM and operator.
 *
 * - Connections: radio connection setups of this SIM. The radio-resource setup lines and the modem
 *   log headers (the log code that the chipset data gives through [UplinkSetupLogCode], with the
 *   inner length that the device profile or the chipset data gives through [UplinkSetupLength]: the
 *   uplink setup message) count the same connections, so each hour uses the larger of the two
 *   counts. Without both values no log header counts.
 * - Exposures: an identity request for the IMSI, IMEI or IMEISV, or a reject with a cause from
 *   [FORCING_CAUSES] (or a network detach without re-attach). At most one exposure counts for each
 *   connection.
 * - At each new hour of elapsed time the analyzer tests the 24 complete hours before it. It emits
 *   [REASON] when [MIN_EXPOSURES] or more exposures occurred and the binomial tail probability of
 *   the exposures under the baseline median is below [TAIL_THRESHOLD]. The finding is rate-based,
 *   so correlation caps it at Info while the baseline learns.
 * - The baseline is the median of `identity_exposure_per_connection` for the SIM and operator: the
 *   all-hours baseline when one exists, else the mean of the weekday and hour medians. A median
 *   below [MIN_BASELINE_P] counts as that value, so sparse hourly bins never turn three exposures
 *   into a finding.
 * - Unknown never gives a finding: no baseline, no operator, no connections, an event of another
 *   SIM or of no SIM, or a monitoring gap that overlaps the window.
 * - A new operator, a SIM change or a clock that goes back (a new boot) starts the counts again.
 *   After a finding the analyzer waits 24 hours before it emits again for the same operator.
 */
class ImsiExposureRatioAnalyzer @Inject constructor(
    private val baselines: Optional<BaselineQuery>,
    private val uplinkSetupLength: Optional<UplinkSetupLength> = Optional.empty(),
    private val uplinkSetupLogCode: Optional<UplinkSetupLogCode> = Optional.empty(),
) : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy {
        AnalyzerDescriptorYaml.decode(ImsiExposureRatioDescriptor.YAML)
    }

    override fun initialState(): ByteArray = ImsiExposureRatioState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val at = event.ts_elapsed_ns
        if (at < 0) return AnalyzerStep.unchanged(state)
        var current = ImsiExposureRatioState.decode(state)
        if (current.lastEventNs != ImsiExposureRatioState.NONE && at < current.lastEventNs - CLOCK_BACK_NS) {
            // The elapsed clock went back: a new boot. The old hours cannot be placed any more.
            current = ImsiExposureRatioState()
        }
        val (evaluated, findings) = evaluate(current, hourOf(at), ctx)
        val seen = evaluated.copy(
            lastEventNs = maxOf(evaluated.lastEventNs, at),
            lastWallMs = if (event.ts_wall_ms > 0) event.ts_wall_ms else evaluated.lastWallMs,
        )
        val next = apply(seen, event, ctx)
        return AnalyzerStep(next.encode(), findings)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        if (nowNs < 0) return AnalyzerStep.unchanged(state)
        val current = ImsiExposureRatioState.decode(state)
        val (next, findings) = evaluate(current, hourOf(nowNs), ctx)
        return if (next == current && findings.isEmpty()) {
            AnalyzerStep.unchanged(state)
        } else {
            AnalyzerStep(next.encode(), findings)
        }
    }

    /**
     * The test runs once for each new hour: a tick does work when the hour of the time is newer
     * than the last evaluated hour, so at the start of the next hour. Before the first evaluation
     * the tick only records the hour and cannot make a finding, so there is no deadline.
     */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? {
        val current = ImsiExposureRatioState.decode(state)
        val evalHour = current.lastEvalHour
        if (evalHour == ImsiExposureRatioState.NONE || evalHour < 0) return null
        if (evalHour >= Long.MAX_VALUE / HOUR_NS - 1) return null
        return (evalHour + 1) * HOUR_NS
    }

    private fun apply(state: ImsiExposureRatioState, event: NormalizedEvent, ctx: SimContext): ImsiExposureRatioState {
        event.sim_changed?.let { change ->
            if (change.change == SimChanged.Change.CHANGE_UNSPECIFIED) return state
            if (event.sim != ctx.sim.index && event.sim != DEVICE_SIM) return state
            // Another SIM card or profile: its counts and baseline are not the old ones.
            return ImsiExposureRatioState(lastEventNs = state.lastEventNs, lastWallMs = state.lastWallMs)
        }
        event.monitoring_gap?.let { gap ->
            val end = if (gap.end_elapsed_ns > gap.start_elapsed_ns) gap.end_elapsed_ns else event.ts_elapsed_ns
            val newest = if (state.gapEndNs == ImsiExposureRatioState.NONE) end else maxOf(state.gapEndNs, end)
            return state.copy(gapEndNs = newest)
        }
        val kind = kindOf(event) ?: return state
        // Only events of this SIM count: a connection or exposure of no known SIM is not counted.
        if (event.sim != ctx.sim.index) return state
        if (rank(known(event.confidence)) < rank(MIN_CONFIDENCE)) return state
        val plmn = ctx.servingPlmn?.toString() ?: return state
        val base = if (state.plmn != null && state.plmn != plmn) {
            // A new operator: the counts of the old one do not belong to its baseline.
            ImsiExposureRatioState(
                plmn = plmn,
                lastEventNs = state.lastEventNs,
                lastWallMs = state.lastWallMs,
                lastEvalHour = state.lastEvalHour,
                gapEndNs = state.gapEndNs,
            )
        } else {
            state.copy(plmn = plmn)
        }
        val hour = hourOf(event.ts_elapsed_ns)
        val newest = base.hours.lastOrNull()?.hour ?: hour
        // An event older than the window is not counted.
        if (hour <= newest - WINDOW_HOURS) return base
        val high = rank(known(event.confidence)) >= RANK_HIGH
        return when (kind) {
            Kind.RRC_SETUP -> base.withHour(hour) {
                it.copy(rrcSetups = inc(it.rrcSetups), allHigh = it.allHigh && high)
            }
                .copy(exposedSinceSetup = false)
            Kind.META_SETUP -> base.withHour(hour) {
                // One header event stands for `count` frames of the same length.
                val frames = maxOf(event.encrypted_log_meta?.count ?: 1, 1)
                it.copy(metaSetups = incBy(it.metaSetups, frames), allHigh = it.allHigh && high)
            }
                .copy(exposedSinceSetup = false)
            Kind.EXPOSURE -> if (base.exposedSinceSetup) {
                base
            } else {
                base.withHour(hour) {
                    it.copy(
                        exposures = inc(it.exposures),
                        exposureSeqs = (it.exposureSeqs + event.seq).takeLast(MAX_SEQS_PER_HOUR),
                        allHigh = it.allHigh && high,
                    )
                }.copy(exposedSinceSetup = true)
            }
        }
    }

    /** Runs the test once for each new hour, on the 24 complete hours before [hourNow]. */
    private fun evaluate(
        state: ImsiExposureRatioState,
        hourNow: Long,
        ctx: SimContext,
    ): Pair<ImsiExposureRatioState, List<Finding>> {
        val pruned = state.copy(hours = state.hours.filter { it.hour > hourNow - WINDOW_HOURS - 1 })
        if (pruned.lastEvalHour != ImsiExposureRatioState.NONE &&
            hourNow <= pruned.lastEvalHour) return pruned to emptyList()
        val evaluated = pruned.copy(lastEvalHour = hourNow)
        if (pruned.lastEvalHour == ImsiExposureRatioState.NONE) return evaluated to emptyList()
        val finding = test(evaluated, hourNow, ctx) ?: return evaluated to emptyList()
        return evaluated.copy(lastEmitHour = hourNow) to listOf(finding)
    }

    private fun test(state: ImsiExposureRatioState, hourNow: Long, ctx: SimContext): Finding? {
        val plmn = state.plmn ?: return null
        if (state.lastEmitHour != ImsiExposureRatioState.NONE &&
            hourNow - state.lastEmitHour < WINDOW_HOURS) return null
        val windowStartHour = hourNow - WINDOW_HOURS
        if (state.gapEndNs != ImsiExposureRatioState.NONE && state.gapEndNs >= windowStartHour * HOUR_NS) return null
        val window = state.hours.filter { it.hour in windowStartHour until hourNow }
        val connections = window.fold(0L) { sum, h -> saturatingAdd(sum, h.connections.toLong()) }
            .coerceAtMost(MAX_CONNECTIONS.toLong()).toInt()
        val exposures = window.fold(0L) { sum, h -> saturatingAdd(sum, h.exposures.toLong()) }.toInt()
        if (exposures < MIN_EXPOSURES || connections <= 0) return null
        // An exposure always comes in a connection: more exposures than connections means some
        // setups were not seen, so the count is limited to the connections.
        val k = minOf(exposures, connections)
        if (k < MIN_EXPOSURES) return null
        val median = baselineMedian(ctx, plmn) ?: return null
        val p = median.coerceAtLeast(MIN_BASELINE_P)
        val tail = BinomialTail.upperTail(k, connections, p) ?: return null
        if (tail >= TAIL_THRESHOLD) return null
        val ratio = k.toDouble() / connections
        val z = BinomialTail.zScore(k, connections, p)
        val seqs = window.flatMap { it.exposureSeqs }.takeLast(MAX_EVIDENCE)
        if (seqs.isEmpty()) return null
        val confidence = if (window.all { it.allHigh }) Confidence.CONFIDENCE_HIGH else MIN_CONFIDENCE
        val wall = if (state.lastWallMs > 0 && state.lastEventNs != ImsiExposureRatioState.NONE) {
            val sinceMs = ((hourNow * HOUR_NS - state.lastEventNs) / NS_PER_MS).coerceAtLeast(0L)
            saturatingAdd(state.lastWallMs, sinceMs)
        } else {
            0L
        }
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.LOW,
            signalClass = SignalClass.MEDIUM,
            incidentType = IncidentType.SIM_ID_REQUESTED,
            reason = REASON,
            signalKey = "$ID.$REASON",
            phenomenon = PHENOMENON,
            tags = listOfNotNull(
                RATIO_TAG + permille(ratio),
                BASELINE_TAG + permille(median),
                z?.let { Z_TAG + (it * 100).roundToLong() },
            ),
            clusterKey = Finding.NO_CLUSTER,
            evidenceSeqs = seqs,
            gatesEvaluated = emptyList(),
            rateBased = true,
            confidence = confidence,
            cellKey = ctx.cellKey,
            tsElapsedNs = hourNow * HOUR_NS,
            tsEpochMs = wall,
        )
    }

    /**
     * The baseline median of the SIM and operator: the all-hours baseline when one is learned, else
     * the mean of the learned weekday and hour medians. Null when none is learned or the query fails.
     */
    private fun baselineMedian(ctx: SimContext, plmn: String): Double? {
        val query = baselines.orElse(null) ?: return null
        return try {
            val global = query.snapshot(BaselineKey(ctx.sim, plmn, METRIC))?.let(::medianOf)
            global ?: (0 until WEEKDAY_HOUR_BINS)
                .mapNotNull { bin -> query.snapshot(BaselineKey(ctx.sim, plmn, METRIC, bin = bin))?.let(::medianOf) }
                .takeIf { it.isNotEmpty() }
                ?.average()
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun medianOf(snapshot: BaselineSnapshot): Double? =
        snapshot.stats[MEDIAN_STAT]?.takeIf { it.isFinite() && it in 0.0..1.0 }

    private fun kindOf(event: NormalizedEvent): Kind? {
        event.rrc_event_observed?.let {
            return if (it.kind == RrcEventObserved.Kind.KIND_CONNECTION_SETUP) Kind.RRC_SETUP else null
        }
        event.encrypted_log_meta?.let {
            // Without a log code and a length from the device data no log header counts as a setup:
            // the analyzer does not guess the message on a phone it has no data for.
            val code = UplinkSetupLogCode.codeOf(uplinkSetupLogCode)
            val length = UplinkSetupLength.lengthOf(uplinkSetupLength)
            val setup = code != null && length != null && it.log_code == code && it.length == length &&
                it.direction != EncryptedLogMeta.Direction.DIRECTION_DL
            return if (setup) Kind.META_SETUP else null
        }
        event.identity_requested?.let {
            return if (it.identity_type in EXPOSED_IDENTITIES) Kind.EXPOSURE else null
        }
        event.reject_received?.let {
            val detachNoReattach = it.procedure == RejectReceived.Procedure.PROCEDURE_DETACH_NW &&
                it.reattach_required == false
            return if (it.cause in FORCING_CAUSES || detachNoReattach) Kind.EXPOSURE else null
        }
        return null
    }

    private fun ImsiExposureRatioState.withHour(
        hour: Long,
        change: (HourCounts) -> HourCounts,
    ): ImsiExposureRatioState {
        val existing = hours.firstOrNull { it.hour == hour }
        val updated = change(existing ?: HourCounts(hour))
        val list = (hours.filter { it.hour != hour } + updated).sortedBy { it.hour }.takeLast(MAX_HOURS)
        return copy(hours = list)
    }

    private fun inc(value: Int): Int = incBy(value, 1)

    private fun incBy(value: Int, by: Int): Int =
        if (by >= Int.MAX_VALUE - value) Int.MAX_VALUE else value + by

    private fun permille(value: Double): Long = (value * 1000.0).roundToLong()

    private fun hourOf(ns: Long): Long = ns / HOUR_NS

    private fun known(confidence: Confidence): Confidence =
        if (confidence == Confidence.CONFIDENCE_UNSPECIFIED) Confidence.CONFIDENCE_LOW else confidence

    private enum class Kind { RRC_SETUP, META_SETUP, EXPOSURE }

    companion object {
        const val ID: String = "imsi_exposure_ratio"
        const val VERSION: Int = 4
        const val REASON: String = "identity_exposure_ratio"
        const val PHENOMENON: String = "imsi_exposure_ratio.ratio"

        /** The baseline metric. */
        const val METRIC: String = "identity_exposure_per_connection"

        /** The baseline statistic that holds the median proportion. */
        const val MEDIAN_STAT: String = "median"

        /** Tags of the finding: the ratio and the baseline median in permille, the z score x 100. */
        const val RATIO_TAG: String = "exposure_ratio_permille:"
        const val BASELINE_TAG: String = "baseline_median_permille:"
        const val Z_TAG: String = "z_score_x100:"

        /** The window of the test: 24 hours. */
        const val WINDOW_HOURS: Int = 24

        /** The fewest exposures that can give a finding. */
        const val MIN_EXPOSURES: Int = 3

        /** A tail probability below this value is unusual. */
        const val TAIL_THRESHOLD: Double = 0.05

        /** The lowest baseline proportion that the test uses: 1 percent. */
        const val MIN_BASELINE_P: Double = 0.01

        /** How many hours the state keeps: the window and the current hour. */
        const val MAX_HOURS: Int = WINDOW_HOURS + 1

        /** How many exposure sequence numbers one hour keeps. */
        const val MAX_SEQS_PER_HOUR: Int = 8

        /** How many evidence events a finding carries. */
        const val MAX_EVIDENCE: Int = 32

        /** The most connections that one test counts. More are counted as this value. */
        const val MAX_CONNECTIONS: Int = 100_000

        /** Reject causes that make the phone send its permanent identity again. */
        val FORCING_CAUSES: Set<Int> = setOf(3, 6, 7, 8, 9, 11, 12, 13, 14, 15, 27, 35)

        /** Identity requests that expose a permanent identity. */
        val EXPOSED_IDENTITIES: Set<IdentityType> = setOf(
            IdentityType.IDENTITY_TYPE_IMSI,
            IdentityType.IDENTITY_TYPE_IMEI,
            IdentityType.IDENTITY_TYPE_IMEISV,
        )

        const val HOUR_NS: Long = 3_600_000_000_000L
        private const val NS_PER_MS: Long = 1_000_000L
        private const val WEEKDAY_HOUR_BINS: Int = 168
        private const val DEVICE_SIM: Int = -1

        /** An event this much older than the newest one means the elapsed clock went back. */
        private const val CLOCK_BACK_NS: Long = 60_000_000_000L

        private val MIN_CONFIDENCE = Confidence.CONFIDENCE_MEDIUM

        private val REQUIRES: Set<CapabilityId> = setOf(
            CapabilityId("obs.nas.identity_request"),
            CapabilityId("obs.nas.reject"),
            CapabilityId("obs.meta.rrc_nas"),
        )
    }
}
