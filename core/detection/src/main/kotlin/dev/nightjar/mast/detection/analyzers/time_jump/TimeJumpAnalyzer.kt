package dev.nightjar.mast.detection.analyzers.time_jump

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
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport
import dev.nightjar.mast.detection.analyzers.network_name_anomaly.MccTimeZones
import dev.nightjar.mast.detection.analyzers.time_jump.TimeJumpState.Companion.NONE
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetworkTimeObserved
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import javax.inject.Inject

/**
 * Checks the network time and time zone that the cells send ([REASON_NITZ]).
 *
 * A time zone update is odd when it has:
 * - an offset outside UTC-12 to UTC+14 ([FIELD_TZ_RANGE]);
 * - an offset that is not valid in the country of the serving cell ([FIELD_TZ_COUNTRY]). The
 *   country table ([MccTimeZones]) holds the standard and the daylight saving offsets of each
 *   country, so a correct daylight saving change is never odd;
 * - a daylight saving field above [MAX_DST] or below 0 ([FIELD_DST]);
 * - a network time [MAX_TIME_DIFFERENCE_MS] or more away from the phone clock while a satellite
 *   fix came in the last [GNSS_TIME_MAX_AGE_NS] ([FIELD_TIME]). The clock then follows satellite
 *   time, so the difference is a jump of the network time. Without a recent satellite fix the time
 *   is not checked, because the clock may follow the network itself.
 *
 * Unknown is never evidence: an absent offset (no time zone in the update) is not checked, an
 * unknown country gives no country check, and no recent satellite fix gives no time check. An
 * offset of 0 that the network sent is checked like any other.
 *
 * The country is the one of the last serving cell with a valid network code. Before the first
 * serving cell it comes from the SIM context: the serving network, then the country code.
 * Travel to another country is therefore quiet: the new serving cell sets the new country.
 *
 * The state holds the serving country, the time of the last satellite fix and the recent reports.
 * The same anomaly is reported once per [REPORT_HOLD_NS]. Events below MEDIUM confidence are
 * skipped. A time jump backwards of the event clock forgets the satellite time and the reports, and
 * keeps the country.
 */
class TimeJumpAnalyzer @Inject constructor() : Analyzer {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(CapabilityId("obs.time.nitz")),
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor by lazy { AnalyzerDescriptorYaml.decode(TimeJumpDescriptor.YAML) }

    override fun initialState(): ByteArray = TimeJumpState().encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val cell = event.cell_observed
        val time = event.network_time_observed
        val position = event.position_observed
        if (cell == null && time == null && position == null) return AnalyzerStep.unchanged(state)
        val now = event.ts_elapsed_ns
        val decoded = TimeJumpState.decode(state)
        val jumped = decoded.lastNs != NONE && now < decoded.lastNs
        val base = if (jumped) TimeJumpState(servingMcc = decoded.servingMcc) else decoded
        val old = prune(base, now).copy(lastNs = now)
        if (AnalyzerSupport.rank(event.confidence) < AnalyzerSupport.RANK_MEDIUM) return AnalyzerStep(old.encode())
        return when {
            cell != null -> AnalyzerStep(onCell(old, cell).encode())
            time != null -> onTime(old, time, event, ctx)
            position != null -> AnalyzerStep(onPosition(old, position, now).encode())
            else -> AnalyzerStep(old.encode())
        }
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep.unchanged(state)

    /** The tick keeps the state as it is, so only an event has work. */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    private fun prune(s: TimeJumpState, now: Long): TimeJumpState {
        val reported = s.reported.filter { AnalyzerSupport.saturatingSub(now, it.atNs) in 0 until REPORT_HOLD_NS }
        return if (reported.size == s.reported.size) s else s.copy(reported = reported)
    }

    /** Only a serving cell with a valid network code sets the country. */
    private fun onCell(old: TimeJumpState, observed: CellObserved): TimeJumpState {
        if (!observed.serving) return old
        val key = observed.cell ?: return old
        return if (AnalyzerSupport.hasValidPlmn(key.mcc, key.mnc)) old.copy(servingMcc = key.mcc) else old
    }

    private fun onPosition(old: TimeJumpState, position: PositionObserved, now: Long): TimeJumpState {
        val usable = position.provider == PositionObserved.Provider.PROVIDER_GNSS && position.valid && position.accuracy_m > 0
        return if (usable) old.copy(gnssNs = now) else old
    }

    private fun onTime(old: TimeJumpState, time: NetworkTimeObserved, event: NormalizedEvent, ctx: SimContext): AnalyzerStep {
        val now = event.ts_elapsed_ns
        val mcc = old.servingMcc.ifEmpty { ctx.servingPlmn?.mcc ?: ctx.countryMcc.orEmpty() }
        val odd = oddFields(time, mcc, old.gnssNs, now)
        if (odd.isEmpty()) return AnalyzerStep(old.encode())
        val reportKey = "nitz:$mcc:${time.tz_offset_quarter_hours ?: "-"}:${time.dst}:${odd.joinToString(",")}".take(MAX_KEY_CHARS)
        if (held(old, reportKey, now)) return AnalyzerStep(old.encode())
        val finding = Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.LOW,
            signalClass = SignalClass.WEAK,
            incidentType = IncidentType.UNTRUSTED_TOWER,
            reason = REASON_NITZ,
            signalKey = "$ID.$REASON_NITZ",
            phenomenon = "$ID.$REASON_NITZ",
            tags = odd.map { "$ID.nitz.$it" },
            clusterKey = AnalyzerSupport.clusterKeyOf(ctx.cellKey) ?: Finding.NO_CLUSTER,
            evidenceSeqs = listOf(event.seq),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = if (event.confidence == Confidence.CONFIDENCE_HIGH) Confidence.CONFIDENCE_HIGH else Confidence.CONFIDENCE_MEDIUM,
            cellKey = ctx.cellKey,
            tsElapsedNs = now,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
            formatArgs = emptyList(),
        )
        return AnalyzerStep(remember(old, reportKey, now).encode(), listOf(finding))
    }

    private fun held(s: TimeJumpState, key: String, now: Long): Boolean =
        s.reported.any { it.key == key && AnalyzerSupport.saturatingSub(now, it.atNs) in 0 until REPORT_HOLD_NS }

    private fun remember(s: TimeJumpState, key: String, now: Long): TimeJumpState =
        s.copy(reported = (s.reported.filter { it.key != key } + TimeReport(key, now)).takeLast(TimeJumpState.MAX_REPORTED))

    companion object {
        const val ID: String = "time_jump"
        const val VERSION: Int = 1
        const val REASON_NITZ: String = "nitz_odd"

        /** Every reason of this analyzer. */
        val REASONS: Set<String> = setOf(REASON_NITZ)

        const val FIELD_TZ_RANGE: String = "tz_range"
        const val FIELD_TZ_COUNTRY: String = "tz_country"
        const val FIELD_DST: String = "dst"
        const val FIELD_TIME: String = "time"

        /** The largest valid daylight saving value (+2 hours). */
        const val MAX_DST: Int = 2

        /** A network time this far or farther from the satellite time is odd: 5 minutes. */
        const val MAX_TIME_DIFFERENCE_MS: Long = 300_000L

        /** A satellite fix stands for satellite time for 10 minutes. */
        const val GNSS_TIME_MAX_AGE_NS: Long = 600_000_000_000L

        /** The same time anomaly is reported once an hour. */
        const val REPORT_HOLD_NS: Long = 3_600L * 1_000_000_000L

        private const val MAX_KEY_CHARS = 150

        /** The names of the odd parts of [time]: [FIELD_TZ_RANGE], [FIELD_TZ_COUNTRY], [FIELD_DST] and [FIELD_TIME]. */
        internal fun oddFields(time: NetworkTimeObserved, mcc: String, gnssNs: Long, now: Long): List<String> {
            val odd = ArrayList<String>(4)
            // An absent offset (the update had no time zone) is not checked. A sent offset of 0 is.
            val tz = time.tz_offset_quarter_hours
            if (tz != null) {
                if (tz < MccTimeZones.MIN_QUARTER_HOURS || tz > MccTimeZones.MAX_QUARTER_HOURS) {
                    odd += FIELD_TZ_RANGE
                } else {
                    val zones = MccTimeZones.of(mcc)
                    if (zones != null && tz !in zones.quarterHours) odd += FIELD_TZ_COUNTRY
                }
            }
            if (time.dst < 0 || time.dst > MAX_DST) odd += FIELD_DST
            val satelliteTime = gnssNs != NONE && AnalyzerSupport.saturatingSub(now, gnssNs) in 0..GNSS_TIME_MAX_AGE_NS
            val delta = time.delta_to_local_ms
            if (satelliteTime && (delta >= MAX_TIME_DIFFERENCE_MS || delta <= -MAX_TIME_DIFFERENCE_MS)) odd += FIELD_TIME
            return odd
        }
    }
}
