package dev.nightjar.mast.detection.analyzers.location_inconsistent_cell

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import dev.nightjar.mast.detection.analyzers.location_mismatch.LocationMismatchAnalyzer
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryAnalyzer
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.clusterKeyOf
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub

/**
 * The location-inconsistent cell detector. It compares the serving tower with this phone's own
 * history of where that tower served it. No external tower database is used.
 *
 * Reasons:
 * - `far_from_prior`: the phone is more than [FAR_M] (less the position accuracy) from the mean
 *   place where the serving tower served it before. Reported at most once per tower per
 *   [REPORT_INTERVAL_NS].
 * - `impossible_speed`: the last [LocationInconsistentCellState.MAX_HOPS] serving towers, all with
 *   a place in the history, imply more than [MAX_SPEED_KMH] on both legs, with no flight context.
 *
 * Learning: a serving tower and a valid position within [FIX_MAX_AGE_NS] of each other, with an
 * accuracy of at most [MAX_ACCURACY_M], move the tower's mean place. A position far from the mean
 * is not learned, so a cloned tower identity cannot pull the history to itself.
 *
 * No finding:
 * - No history for the tower. The analyzer records the tower as `noPrior` (shown as "No record on
 *   this phone") and starts its history.
 * - An unknown position, a stale or coarse position, an unknown tower, or a record below medium
 *   confidence. A device-wide cell record does not say which SIM saw it, so it is ignored.
 * - For `impossible_speed`: airplane mode or radio off now or in the last [FLIGHT_WINDOW_NS], or a
 *   flight context that is not known yet (the analyzer watched for less than [FLIGHT_WINDOW_NS]).
 *
 * The places are history ([HistoryAnalyzer]). They are saved apart from the checkpoint and come
 * back after a lane reset (a monitoring gap, a lost SIM context) and after a restart of the phone.
 * With each place comes the age of its last `far_from_prior` finding, so a place that was reported
 * stays quiet for the rest of [REPORT_INTERVAL_NS] over a gap: the time of the gap is not counted.
 * The serving tower, the chain of towers, the last position and the flight window are machine state
 * and start again.
 */
internal class LocationInconsistentCellAnalyzer : Analyzer, HistoryAnalyzer {

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor get() = LocationMismatchAnalyzer.DESCRIPTOR

    override fun initialState(): ByteArray = LocationInconsistentCellState().encode()

    override val historyVersion: Int = HISTORY_VERSION

    override fun exportHistory(state: ByteArray): ByteArray? = historyOf(state)

    override fun importHistory(history: ByteArray): ByteArray? = historyOf(history)

    // The history is a state with the places and the ages of their reports and no machine state, so
    // one function reads both. A state that does not parse, or that holds no place, gives null.
    private fun historyOf(bytes: ByteArray): ByteArray? =
        LocationInconsistentCellState.decode(bytes).historyOnly().takeIf { it.places.isNotEmpty() }?.encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val at = event.ts_elapsed_ns
        // A state that is only history holds ages: the first event gives them a time.
        val before = LocationInconsistentCellState.decode(state).rebasedAt(at)
        var s = before.copy(firstEventNs = if (before.firstEventNs == LocationInconsistentCellState.NONE) at else before.firstEventNs)
        val findings = mutableListOf<Finding>()

        event.radio_power_changed?.let { power ->
            val flight = power.airplane_mode || !power.radio_on
            // The end of a flight is still flight context: the window runs from the last moment of it.
            if (flight || s.flightNow) s = s.copy(lastFlightNs = at)
            s = s.copy(flightNow = flight)
        }

        event.position_observed?.let { position ->
            val fix = fixOf(position, at, event.seq) ?: return@let
            s = s.copy(fix = fix)
            val serving = s.serving
            if (serving != null && fresh(s.servingAtNs, at)) s = check(s, serving, s.servingSeq, event, ctx, findings)
        }

        val record = event.cell_observed
        if (record != null && event.sim == ctx.sim.index && record.serving && record.registered && rank(event.confidence) >= MIN_RANK) {
            val tower = record.cell?.let(::towerOf)
            if (tower == null) {
                s = s.copy(serving = null, servingSeq = -1L, servingAtNs = LocationInconsistentCellState.NONE, hops = emptyList())
            } else {
                if (tower != s.serving) s = hop(s, tower, event, ctx, findings)
                s = s.copy(serving = tower, servingSeq = event.seq, servingAtNs = at)
                val fix = s.fix
                if (fix != null && fresh(fix.atNs, at)) s = check(s, tower, event.seq, event, ctx, findings)
            }
        }
        return AnalyzerStep(s.encode(), findings)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val s = LocationInconsistentCellState.decode(state).rebasedAt(nowNs)
        val fix = s.fix?.takeIf { fresh(it.atNs, nowNs) }
        return AnalyzerStep(s.copy(fix = fix).encode())
    }

    /**
     * No time work: a tick here would only drop old data, and every event already drops it. Nothing
     * can make a finding at a later time, so only an event wakes the lane.
     */
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null

    /** Compares [tower] with the last position, and learns the position when they agree. */
    private fun check(
        state: LocationInconsistentCellState,
        tower: TowerId,
        cellSeq: Long,
        event: NormalizedEvent,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): LocationInconsistentCellState {
        val fix = state.fix ?: return state
        val at = event.ts_elapsed_ns
        val place = state.places.firstOrNull { it.tower == tower }
        if (place == null) {
            val learned = TowerPlace(tower, fix.latE7, fix.lonE7, 1, at, LocationInconsistentCellState.NONE)
            return state.copy(noPrior = tower, places = keep(state.places, learned))
        }
        val distance = distanceM(place.latE7, place.lonE7, fix.latE7, fix.lonE7)
        if (distance - fix.accuracyM > FAR_M) {
            val due = place.reportedNs == LocationInconsistentCellState.NONE ||
                saturatingSub(at, place.reportedNs) > REPORT_INTERVAL_NS
            if (due) {
                findings += findingOf(REASON_FAR, listOf(cellSeq, fix.seq), tower, event, ctx)
            }
            val seen = place.copy(lastSeenNs = at, reportedNs = if (due) at else place.reportedNs)
            return state.copy(places = keep(state.places, seen))
        }
        val weight = place.fixes.toLong()
        val learned = place.copy(
            latE7 = mean(place.latE7, fix.latE7, weight),
            lonE7 = mean(place.lonE7, fix.lonE7, weight),
            fixes = (place.fixes + 1).coerceAtMost(LocationInconsistentCellState.MAX_WEIGHT),
            lastSeenNs = at,
        )
        return state.copy(places = keep(state.places, learned))
    }

    /** Adds a serving change to the chain and checks the speed it implies. */
    private fun hop(
        state: LocationInconsistentCellState,
        tower: TowerId,
        event: NormalizedEvent,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): LocationInconsistentCellState {
        val place = state.places.firstOrNull { it.tower == tower }
            // A tower with no place breaks the chain: its location is not known.
            ?: return state.copy(hops = emptyList())
        val at = event.ts_elapsed_ns
        val hops = (state.hops + Hop(tower, place.latE7, place.lonE7, at, event.seq)).takeLast(LocationInconsistentCellState.MAX_HOPS)
        if (hops.size < LocationInconsistentCellState.MAX_HOPS) return state.copy(hops = hops)
        val impossible = hops.zipWithNext().all { (a, b) -> impossibleLeg(a, b) }
        if (!impossible || !flightContextClear(state, at)) return state.copy(hops = hops)
        findings += findingOf(REASON_SPEED, hops.map { it.seq }, tower, event, ctx)
        // Start a new chain, so the same hops do not report again.
        return state.copy(hops = hops.takeLast(1))
    }

    private fun flightContextClear(state: LocationInconsistentCellState, at: Long): Boolean {
        if (state.flightNow) return false
        if (state.firstEventNs == LocationInconsistentCellState.NONE || saturatingSub(at, state.firstEventNs) < FLIGHT_WINDOW_NS) return false
        val last = state.lastFlightNs
        return last == LocationInconsistentCellState.NONE || saturatingSub(at, last) > FLIGHT_WINDOW_NS
    }

    private fun findingOf(reason: String, seqs: List<Long>, tower: TowerId, event: NormalizedEvent, ctx: SimContext): Finding {
        val key = cellKeyOf(tower)
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.LOW,
            signalClass = SignalClass.WEAK,
            incidentType = IncidentType.UNTRUSTED_TOWER,
            reason = reason,
            signalKey = "$ID.$reason",
            phenomenon = "$PHENOMENON_PREFIX$reason",
            tags = listOf(TAG),
            clusterKey = clusterKeyOf(key) ?: Finding.NO_CLUSTER,
            evidenceSeqs = seqs.filter { it >= 0 }.distinct().ifEmpty { listOf(event.seq) },
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            cellKey = key,
            tsElapsedNs = event.ts_elapsed_ns,
            tsEpochMs = event.ts_wall_ms.coerceAtLeast(0L),
        )
    }

    companion object {
        private const val NANOS_PER_SECOND: Long = 1_000_000_000L

        /** The descriptor ID and the Hilt map key. */
        const val ID: String = "location_inconsistent_cell"

        /** The descriptor version. */
        const val VERSION: Int = 3

        /**
         * The version of the history bytes. A history of the earlier format, with times of 0, is
         * still read as a state with times, so the learned places stay over the update.
         */
        const val HISTORY_VERSION: Int = 1

        const val REASON_FAR: String = "far_from_prior"
        const val REASON_SPEED: String = "impossible_speed"
        const val PHENOMENON_PREFIX: String = "tower.location_inconsistent."
        const val TAG: String = "location_inconsistent_cell"

        /** A position further than this from the tower's mean place is a mismatch. */
        const val FAR_M: Double = 20_000.0

        /** A speed above this between serving towers is not possible on the ground. */
        const val MAX_SPEED_KMH: Double = 350.0

        /** Each tower place may be off by this much, so a leg is shortened by it before the speed check. */
        const val TOWER_SLACK_M: Double = 10_000.0

        /**
         * A position is used only with a serving report within this time. Moving [FAR_M] in this
         * time needs more than 600 km/h, so a stale serving report cannot look like a mismatch.
         */
        const val FIX_MAX_AGE_NS: Long = 2L * 60L * NANOS_PER_SECOND

        /** A coarser position is not used. */
        const val MAX_ACCURACY_M: Long = 3_000L

        /** Airplane mode or radio off within this time is flight context. */
        const val FLIGHT_WINDOW_NS: Long = 30L * 60L * NANOS_PER_SECOND

        /** One tower gives at most one far_from_prior finding within this time. */
        const val REPORT_INTERVAL_NS: Long = 6L * 60L * 60L * NANOS_PER_SECOND

        private const val MIN_RANK = 2
        private const val EARTH_RADIUS_M = 6_371_000.0
        private const val E7 = 10_000_000.0
        private const val MAX_LAT_E7 = 900_000_000
        private const val MAX_LON_E7 = 1_800_000_000
        private const val MAX_ECI: Long = (1L shl 28) - 1
        private const val MAX_NCI: Long = (1L shl 36) - 1
        private const val MAX_LEGACY_CELL_ID: Long = (1L shl 28) - 1

        private val REQUIRES: Set<CapabilityId> = setOf(
            CapabilityId("obs.cell.serving"),
            CapabilityId("obs.loc.position"),
            CapabilityId("data.cell_history"),
        )

        /**
         * The tower of [key], or null when the cell ID is missing, a sentinel or out of range, or when
         * the cell is a satellite cell. One satellite cell covers hundreds of kilometres, so a phone
         * moves far inside it, and the satellite cell changes with the satellite, not with the place.
         */
        internal fun towerOf(key: CellKey): TowerId? {
            if (key.ntn) return null
            val family = when (key.net_type) {
                NetType.NET_TYPE_GSM, NetType.NET_TYPE_UMTS, NetType.NET_TYPE_LTE, NetType.NET_TYPE_NR_SA -> key.net_type.value
                NetType.NET_TYPE_NR_NSA -> NetType.NET_TYPE_NR_SA.value
                else -> return null
            }
            val max = when (key.net_type) {
                NetType.NET_TYPE_LTE -> MAX_ECI
                NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA -> MAX_NCI
                else -> MAX_LEGACY_CELL_ID
            }
            if (key.cell_id <= 0L || key.cell_id > max) return null
            if (!isCode(key.mcc, 3..3) || !isCode(key.mnc, 2..3)) return null
            return TowerId(family, key.mcc, key.mnc, key.tac_or_lac.toLong() and 0xFFFF_FFFFL, key.cell_id)
        }

        /** The fix of [position], or null when it is not valid, out of range or too coarse. */
        internal fun fixOf(position: PositionObserved, atNs: Long, seq: Long): Fix? {
            if (!position.valid) return null
            if (position.lat_e7 !in -MAX_LAT_E7..MAX_LAT_E7 || position.lon_e7 !in -MAX_LON_E7..MAX_LON_E7) return null
            val accuracy = position.accuracy_m.toLong() and 0xFFFF_FFFFL
            if (accuracy == 0L || accuracy > MAX_ACCURACY_M) return null
            return Fix(position.lat_e7, position.lon_e7, accuracy, atNs, seq)
        }

        /** The great-circle distance in metres. */
        internal fun distanceM(lat1E7: Int, lon1E7: Int, lat2E7: Int, lon2E7: Int): Double {
            val lat1 = Math.toRadians(lat1E7 / E7)
            val lat2 = Math.toRadians(lat2E7 / E7)
            val dLat = lat2 - lat1
            val dLon = Math.toRadians((lon2E7.toLong() - lon1E7.toLong()) / E7)
            val h = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
            return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(h)))
        }

        internal fun impossibleLeg(a: Hop, b: Hop): Boolean {
            val distance = distanceM(a.latE7, a.lonE7, b.latE7, b.lonE7)
            if (distance < FAR_M) return false
            val seconds = saturatingSub(b.atNs, a.atNs).coerceAtLeast(NANOS_PER_SECOND) / NANOS_PER_SECOND.toDouble()
            val kmh = (distance - TOWER_SLACK_M) / seconds * 3.6
            return kmh > MAX_SPEED_KMH
        }

        private fun mean(current: Int, sample: Int, weight: Long): Int =
            (current.toLong() + (sample.toLong() - current.toLong()) / (weight + 1)).toInt()

        private fun keep(places: List<TowerPlace>, place: TowerPlace): List<TowerPlace> =
            (places.filterNot { it.tower == place.tower } + place)
                .sortedBy { it.lastSeenNs }
                .takeLast(LocationInconsistentCellState.MAX_TOWERS)

        private fun fresh(thenNs: Long, nowNs: Long): Boolean =
            thenNs != LocationInconsistentCellState.NONE && saturatingSub(nowNs, thenNs) in 0..FIX_MAX_AGE_NS

        private fun isCode(value: String, lengths: IntRange): Boolean = value.length in lengths && value.all { it in '0'..'9' }

        private fun cellKeyOf(t: TowerId): CellKey? {
            val type = NetType.fromValue(t.family) ?: return null
            return CellKey(net_type = type, mcc = t.mcc, mnc = t.mnc, tac_or_lac = t.tac.toInt(), cell_id = t.cellId)
        }
    }
}
