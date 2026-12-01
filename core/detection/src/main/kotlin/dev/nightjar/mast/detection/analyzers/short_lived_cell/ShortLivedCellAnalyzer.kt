package dev.nightjar.mast.detection.analyzers.short_lived_cell

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerStrings
import dev.nightjar.mast.core.api.analyzer.descriptor.ChangelogEntry
import dev.nightjar.mast.core.api.analyzer.descriptor.MinConfidence
import dev.nightjar.mast.core.api.analyzer.descriptor.SignalMapping
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryAnalyzer
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import javax.inject.Inject
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.rank
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.clusterKeyOf
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingAdd
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.saturatingSub

/**
 * The short-lived cell detector: a tower never seen at a familiar place serves briefly, then is not
 * seen again on the next [MISSED_VISITS] visits to that place.
 *
 * - A place is the geohash of a position, [PRECISION] characters (about 1.2 km by 0.6 km), so the
 *   key stays stable under the jitter of a coarse position. A position with an accuracy over
 *   [MAX_ACCURACY_M] is not used.
 * - A visit starts when the place changes, or when the last position at the place is older than
 *   [VISIT_GAP_NS]. It ends at the next visit anywhere, or when a tick finds no position for
 *   [VISIT_GAP_NS].
 * - A place is familiar after [FAMILIAR_VISITS] visits over [FAMILIAR_SPAN_MS] of wall-clock time.
 *   Before that, every serving tower joins the known towers of the place.
 * - At a familiar place, a tower that is not known becomes a candidate. It joins the known towers
 *   when it is seen again on a later visit, or when it serves for longer than [SHORT_LIFE_NS].
 * - When the [MISSED_VISITS]th visit after its first visit ends without it, the analyzer emits the
 *   finding with the time of the first sighting, and the tower joins the known towers.
 *
 * No finding:
 * - A place that is not familiar yet, an unknown or stale position (over [FIX_MAX_AGE_NS] before
 *   the serving report), an unknown tower, or a serving record below medium confidence. A
 *   device-wide cell record does not say which SIM saw it, so it is ignored.
 * - A tower of a network that the place knows for less than [FAMILIAR_VISITS] visits or
 *   [FAMILIAR_SPAN_MS]: it joins the known towers (a SIM change, a trip abroad). Many new towers in one visit (more than [MAX_NEW_PER_VISIT]): they are a spread
 *   over the place, so they all join the known towers.
 * - A monitoring gap: it drops every candidate and ends the visit without counting it, because a
 *   tower could have served unseen.
 * - A visit without one serving, registered report of this SIM (airplane mode, no service): it
 *   does not count as a visit, because the radio did not look at the towers of the place. Any such
 *   report during the visit counts, also one without a usable cell identity or one long after the
 *   last position.
 * - A serving report during an emergency call: the call can camp the phone on any tower. The
 *   analyzer reads the call state of the app's one call context from the SIM context
 *   ([SimContext.callActivity]); it covers both SIMs. A finding made during an emergency call is
 *   dropped by the runner (`quietDuringEmergencyCall`).
 *
 * The places are history ([HistoryAnalyzer]): they are saved apart from the checkpoint and come back
 * after a restart of the phone, so the places stay familiar. The visit in progress and the waiting
 * new towers are machine state: a checkpoint holds them, and a restart of the phone drops them, which
 * gives no finding for that visit. History that is lost gives no finding until the places are
 * familiar again.
 */
class ShortLivedCellAnalyzer @Inject constructor() : Analyzer, HistoryAnalyzer {

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    override val descriptor: AnalyzerDescriptor = DESCRIPTOR

    override fun initialState(): ByteArray = ShortLivedCellState().encode()

    override val historyVersion: Int = HISTORY_VERSION

    override fun exportHistory(state: ByteArray): ByteArray? = historyOf(state)

    override fun importHistory(history: ByteArray): ByteArray? = historyOf(history)

    // The history is a state with no machine state, so one function reads both. A state that does
    // not parse decodes to a new state, which has no places: that gives null.
    private fun historyOf(bytes: ByteArray): ByteArray? =
        ShortLivedCellState.decode(bytes).takeIf { it.places.isNotEmpty() }?.historyOnly()?.encode()

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        var s = ShortLivedCellState.decode(state)
        val at = event.ts_elapsed_ns
        val findings = mutableListOf<Finding>()

        if (event.monitoring_gap != null) {
            s = ShortLivedCellState(current = null, places = s.places.map { it.copy(candidates = emptyList()) })
        }

        event.position_observed?.let { position ->
            val key = placeKeyOf(position) ?: return@let
            s = onFix(s, key, at, event.ts_wall_ms, ctx, findings)
        }

        val record = event.cell_observed
        // An emergency call can camp the phone on any tower, so a report during one says nothing
        // about the place: it is neither a sighting nor proof that the radio saw the place. The
        // call state comes from the one call context of the app, through the SIM context.
        if (record != null && event.sim == ctx.sim.index && record.serving && record.registered &&
            rank(event.confidence) >= MIN_RANK && ctx.callActivity != CallActivity.EMERGENCY_CALL
        ) {
            val place = s.current?.let { key -> s.places.firstOrNull { it.key == key } }
            if (place != null) {
                // The SIM had service during the open visit: a candidate tower that is missing on
                // this visit now counts as missing. This holds also for a report without a usable
                // cell identity or a report long after the last fix.
                val served = if (place.servedVisit == place.visits) place else place.copy(servedVisit = place.visits)
                s = replace(s, served)
                val tower = record.cell?.let(::towerOf)
                if (tower != null && saturatingSub(at, served.lastFixNs) in 0..FIX_MAX_AGE_NS) {
                    s = replace(s, sighting(served, tower, event))
                }
            }
        }
        return AnalyzerStep(s.encode(), findings)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        val s = ShortLivedCellState.decode(state)
        val key = s.current ?: return AnalyzerStep(s.encode())
        val place = s.places.firstOrNull { it.key == key } ?: return AnalyzerStep(s.copy(current = null).encode())
        if (saturatingSub(nowNs, place.lastFixNs) <= VISIT_GAP_NS) return AnalyzerStep(s.encode())
        val findings = mutableListOf<Finding>()
        val ended = replace(s, endVisit(place, ctx, findings)).copy(current = null)
        return AnalyzerStep(ended.encode(), findings)
    }

    // A visit ends when no position came for longer than [VISIT_GAP_NS], which [onTick] tests with a
    // strict "more than". A current place that the table lost is closed at once.
    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? {
        val s = try {
            ShortLivedCellState.decode(state)
        } catch (e: Exception) {
            return null
        }
        val key = s.current ?: return null
        val place = s.places.firstOrNull { it.key == key } ?: return nowNs
        return saturatingAdd(place.lastFixNs, VISIT_GAP_NS + 1)
    }

    private fun onFix(
        state: ShortLivedCellState,
        key: String,
        at: Long,
        wallMs: Long,
        ctx: SimContext,
        findings: MutableList<Finding>,
    ): ShortLivedCellState {
        var s = state
        val currentPlace = s.current?.let { current -> s.places.firstOrNull { it.key == current } }
        val sameVisit = currentPlace != null && currentPlace.key == key &&
            saturatingSub(at, currentPlace.lastFixNs) in 0..VISIT_GAP_NS
        if (currentPlace != null && !sameVisit) s = replace(s, endVisit(currentPlace, ctx, findings))
        val wall = wallMs.takeIf { it > 0L } ?: ShortLivedCellState.NONE
        val existing = s.places.firstOrNull { it.key == key }
        val place = existing ?: Place(key, ShortLivedCellState.NONE, ShortLivedCellState.NONE, 0, at, emptyList(), emptyList())
        val started = if (sameVisit) place else place.copy(visits = (place.visits + 1).coerceAtMost(ShortLivedCellState.MAX_VISITS))
        val updated = started.copy(
            firstWallMs = if (started.firstWallMs == ShortLivedCellState.NONE) wall else started.firstWallMs,
            lastWallMs = if (wall != ShortLivedCellState.NONE) wall else started.lastWallMs,
            lastFixNs = at,
        )
        return replace(s, updated).copy(current = key)
    }

    /**
     * Settles the candidates of [place] at the end of its current visit.
     *
     * A visit without one usable serving report of this SIM (airplane mode, no service, the radio
     * off, only reports during an emergency call) says nothing about the towers of the place: it
     * does not count as a visit, so it neither settles a candidate nor counts towards a familiar
     * place. The visit counter goes back by one. At the counter cap it stays.
     */
    private fun endVisit(place: Place, ctx: SimContext, findings: MutableList<Finding>): Place {
        if (place.servedVisit != place.visits) {
            val back = if (place.visits in 1 until ShortLivedCellState.MAX_VISITS) place.visits - 1 else place.visits
            return place.copy(visits = back)
        }
        var known = place.known
        val kept = ArrayList<Candidate>()
        for (c in place.candidates) {
            when {
                c.firstVisit >= place.visits ->
                    if (saturatingSub(c.lastNs, c.firstNs) > SHORT_LIFE_NS) known = remember(known, c.tower) else kept += c
                place.visits - c.firstVisit >= MISSED_VISITS -> {
                    findings += findingOf(c, ctx)
                    known = remember(known, c.tower)
                }
                else -> kept += c
            }
        }
        return place.copy(known = known, candidates = kept)
    }

    private fun sighting(place: Place, tower: TowerId, event: NormalizedEvent): Place {
        val hash = tower.hash()
        if (hash in place.known) return place.copy(known = remember(place.known, tower))
        val at = event.ts_elapsed_ns
        val candidate = place.candidates.firstOrNull { it.tower == tower }
        if (candidate != null) {
            val others = place.candidates - candidate
            val seenAgain = place.visits > candidate.firstVisit
            val longLived = saturatingSub(at, candidate.firstNs) > SHORT_LIFE_NS
            return if (seenAgain || longLived) {
                place.copy(known = remember(place.known, tower), candidates = others)
            } else {
                place.copy(candidates = others + candidate.copy(lastNs = at, lastSeq = event.seq))
            }
        }
        // A network has its own history at a place. One that the place knows for a short time only
        // (a SIM change, a trip abroad) has no known towers yet, so every tower of it is learned.
        val code = plmnOf(tower)
        val network = place.networks.firstOrNull { it.code == code }
        if (network == null) {
            val first = PlaceNetwork(code, place.visits, place.lastWallMs.takeIf { it != ShortLivedCellState.NONE } ?: event.ts_wall_ms)
            val networks = (place.networks + first).takeLast(ShortLivedCellState.MAX_PLMNS)
            return place.copy(networks = networks, known = remember(place.known, tower))
        }
        if (!familiar(place) || !familiar(place, network)) return place.copy(known = remember(place.known, tower))
        // Many new towers in one visit are a spread over the place (a dense city, a walk to the
        // far end of the place), not one tower that appears briefly: they all join the known towers.
        if (place.crowdedVisit == place.visits) return place.copy(known = remember(place.known, tower))
        val thisVisit = place.candidates.filter { it.firstVisit == place.visits }
        if (thisVisit.size >= MAX_NEW_PER_VISIT) {
            val known = thisVisit.fold(place.known) { list, c -> remember(list, c.tower) }
            return place.copy(
                known = remember(known, tower),
                candidates = place.candidates - thisVisit.toSet(),
                crowdedVisit = place.visits,
            )
        }
        val fresh = Candidate(tower, at, event.ts_wall_ms, event.seq, at, event.seq, place.visits)
        return place.copy(candidates = (place.candidates + fresh).takeLast(ShortLivedCellState.MAX_CANDIDATES))
    }

    private fun findingOf(c: Candidate, ctx: SimContext): Finding {
        val key = cellKeyOf(c.tower)
        return Finding(
            analyzerId = ID,
            analyzerVersion = VERSION,
            sim = ctx.sim,
            rawSeverity = RawSeverity.INFO,
            signalClass = SignalClass.WEAK,
            incidentType = IncidentType.UNTRUSTED_TOWER,
            reason = REASON,
            signalKey = "$ID.$REASON",
            phenomenon = PHENOMENON,
            tags = listOf(TAG),
            clusterKey = clusterKeyOf(key) ?: Finding.NO_CLUSTER,
            evidenceSeqs = listOf(c.firstSeq, c.lastSeq).distinct(),
            gatesEvaluated = emptyList(),
            rateBased = false,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            cellKey = key,
            tsElapsedNs = c.firstNs,
            tsEpochMs = c.firstWallMs.coerceAtLeast(0L),
        )
    }

    companion object {
        private const val NANOS_PER_SECOND: Long = 1_000_000_000L

        /** The descriptor ID and the Hilt map key. */
        const val ID: String = "short_lived_cell"

        /** The descriptor version. */
        const val VERSION: Int = 4

        const val REASON: String = "new_cell_familiar_place"
        const val PHENOMENON: String = "tower.short_lived"
        const val TAG: String = "short_lived_cell"

        /** The geohash characters of a place key. */
        const val PRECISION: Int = 6

        /** A coarser position is not used. */
        const val MAX_ACCURACY_M: Long = 1_000L

        /** A serving report counts for the place of a position at most this much older. */
        const val FIX_MAX_AGE_NS: Long = 10L * 60L * NANOS_PER_SECOND

        /** No position at the place for this long ends the visit. */
        const val VISIT_GAP_NS: Long = 60L * 60L * NANOS_PER_SECOND

        /** A place is familiar after this many visits ... */
        const val FAMILIAR_VISITS: Int = 5

        /** The version of the history bytes. */
        const val HISTORY_VERSION: Int = 1

        /** ... over at least this much wall-clock time. */
        const val FAMILIAR_SPAN_MS: Long = 7L * 24L * 60L * 60L * 1_000L

        /** A new tower that serves for longer than this is not short-lived. */
        const val SHORT_LIFE_NS: Long = 2L * 60L * 60L * NANOS_PER_SECOND

        /** Visits after the first sighting that must end without the tower. */
        const val MISSED_VISITS: Int = 3

        /** More new towers than this in one visit are a spread over the place, not a short-lived tower. */
        const val MAX_NEW_PER_VISIT: Int = 2

        private const val MIN_RANK = 2
        private const val ALPHABET = "0123456789bcdefghjkmnpqrstuvwxyz"
        private const val BITS_PER_CHAR = 5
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

        private val DESCRIPTOR: AnalyzerDescriptor = AnalyzerDescriptor(
            id = ID,
            version = VERSION,
            featureId = ID,
            kind = AnalyzerKind.CONSISTENCY,
            requires = CapabilityRequirement(all = REQUIRES),
            consumes = listOf("CellObserved", "PositionObserved", "MonitoringGap"),
            minConfidence = MinConfidence.MEDIUM,
            // An emergency call can camp the phone on any tower, so a report in one says nothing about the place.
            quietDuringEmergencyCall = true,
            defaultEnabled = true,
            severityOut = listOf(RawSeverity.INFO),
            gates = listOf(GateId.ROAMING_FOREIGN_PLMN),
            strings = AnalyzerStrings(
                title = StringRef("@string/short_lived_cell_title"),
                summary = StringRef("@string/short_lived_cell_summary"),
                innocentCauses = listOf(StringRef("@string/short_lived_cell_innocent_1"), StringRef("@string/short_lived_cell_innocent_2")),
                whatToDo = listOf(StringRef("@string/short_lived_cell_todo_1")),
            ),
            sources = emptyList(),
            changelog = listOf(
                ChangelogEntry(1, "2026-11-22", "First version."),
                ChangelogEntry(3, "2026-11-27", "Fewer false alarms: a tower of a network that the place does not know well yet, a spread of many new towers in one visit give no finding."),
                ChangelogEntry(VERSION, "2026-11-30", "A visit without service does not count as a visit. An emergency call is known from the call context of the app."),
            ),
            signals = listOf(SignalMapping(REASON, RawSeverity.INFO, SignalClass.WEAK, IncidentType.UNTRUSTED_TOWER)),
            tiers = setOf(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5),
            implementation = "kotlin:" + ShortLivedCellAnalyzer::class.java.name,
        )

        internal fun familiar(place: Place): Boolean =
            place.visits >= FAMILIAR_VISITS &&
                place.firstWallMs != ShortLivedCellState.NONE &&
                place.lastWallMs != ShortLivedCellState.NONE &&
                saturatingSub(place.lastWallMs, place.firstWallMs) >= FAMILIAR_SPAN_MS

        /** True when [network] served at [place] on enough visits over enough time. */
        internal fun familiar(place: Place, network: PlaceNetwork): Boolean =
            place.visits - network.firstVisit + 1 >= FAMILIAR_VISITS &&
                network.firstWallMs != ShortLivedCellState.NONE &&
                place.lastWallMs != ShortLivedCellState.NONE &&
                saturatingSub(place.lastWallMs, network.firstWallMs) >= FAMILIAR_SPAN_MS

        /** The place key of [position], or null when it is not valid, out of range or too coarse. */
        internal fun placeKeyOf(position: PositionObserved): String? {
            if (!position.valid) return null
            if (position.lat_e7 !in -MAX_LAT_E7..MAX_LAT_E7 || position.lon_e7 !in -MAX_LON_E7..MAX_LON_E7) return null
            val accuracy = position.accuracy_m.toLong() and 0xFFFF_FFFFL
            if (accuracy == 0L || accuracy > MAX_ACCURACY_M) return null
            return geohash(position.lat_e7 / E7, position.lon_e7 / E7, PRECISION)
        }

        /** The standard geohash of a position: longitude first, 5 bits per character. */
        internal fun geohash(lat: Double, lon: Double, precision: Int): String {
            var latLo = -90.0
            var latHi = 90.0
            var lonLo = -180.0
            var lonHi = 180.0
            val out = StringBuilder(precision)
            var even = true
            var bits = 0
            var value = 0
            while (out.length < precision) {
                if (even) {
                    val mid = (lonLo + lonHi) / 2
                    if (lon >= mid) {
                        value = (value shl 1) or 1
                        lonLo = mid
                    } else {
                        value = value shl 1
                        lonHi = mid
                    }
                } else {
                    val mid = (latLo + latHi) / 2
                    if (lat >= mid) {
                        value = (value shl 1) or 1
                        latLo = mid
                    } else {
                        value = value shl 1
                        latHi = mid
                    }
                }
                even = !even
                bits++
                if (bits == BITS_PER_CHAR) {
                    out.append(ALPHABET[value])
                    bits = 0
                    value = 0
                }
            }
            return out.toString()
        }

        /** The tower of [key], or null when the cell ID is missing, a sentinel or out of range. */
        internal fun towerOf(key: CellKey): TowerId? {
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

        /** The network code of [tower]: the country code times 1000, plus the network code. */
        private fun plmnOf(tower: TowerId): Int = tower.mcc.toInt() * 1000 + tower.mnc.toInt()

        private fun remember(known: List<Long>, tower: TowerId): List<Long> {
            val hash = tower.hash()
            return ((known - hash) + hash).takeLast(ShortLivedCellState.MAX_KNOWN)
        }

        private fun replace(state: ShortLivedCellState, place: Place): ShortLivedCellState =
            state.copy(
                places = (state.places.filterNot { it.key == place.key } + place)
                    .sortedBy { it.lastFixNs }
                    .takeLast(ShortLivedCellState.MAX_PLACES),
            )

        private fun isCode(value: String, lengths: IntRange): Boolean = value.length in lengths && value.all { it in '0'..'9' }

        private fun cellKeyOf(t: TowerId): CellKey? {
            val type = NetType.fromValue(t.family) ?: return null
            return CellKey(net_type = type, mcc = t.mcc, mnc = t.mnc, tac_or_lac = t.tac.toInt(), cell_id = t.cellId)
        }
    }
}
