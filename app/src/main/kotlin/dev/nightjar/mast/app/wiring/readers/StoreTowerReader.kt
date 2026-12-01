package dev.nightjar.mast.app.wiring.readers

import dev.nightjar.mast.app.wiring.readmodels.LiveRadioState
import dev.nightjar.mast.app.wiring.readmodels.RadioFold
import dev.nightjar.mast.app.wiring.readmodels.readsOnChange
import dev.nightjar.mast.context.twog.PlaceKeys
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.entity.CellSighting
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.read.CheckResult
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.MapTower
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.core.api.read.TowerFilter
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.core.api.read.TowerTrust
import dev.nightjar.mast.core.api.read.TowerUse
import dev.nightjar.mast.core.api.read.TrustCheck
import dev.nightjar.mast.core.api.read.TrustCheckKind
import dev.nightjar.mast.core.api.read.TrustReason
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.store.CellStore
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.core.api.store.TowerStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.radio.TableChanges
import dev.nightjar.mast.ui.map.tower.TowerTrustJson
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.NetType

/**
 * The periods in which [cellKey] served [sim], from samples in time order. A period ends at the
 * first sample of another cell, or at the last matching sample. Pure, for tests.
 */
internal fun towerUses(sim: SimSlot, cellKey: String, list: List<CellSample>): List<TowerUse> {
    val fold = TowerUseFold(sim, cellKey)
    for (sample in list) fold.add(sample)
    return fold.snapshot(emptyList())
}

/**
 * Builds the uses of one cell one sample at a time, so a long span is read once and then only
 * extended. [snapshot] works on a copy and leaves the fold as it was.
 */
internal class TowerUseFold private constructor(
    private val sim: SimSlot,
    private val cellKey: String,
    private val uses: ArrayList<TowerUse>,
    private var start: Long?,
    private var last: Long,
    private var useType: NetType?,
) {
    constructor(sim: SimSlot, cellKey: String) : this(sim, cellKey, ArrayList(), null, 0L, null)

    /** Adds the next sample, in time order. */
    fun add(sample: CellSample) {
        if (sample.cellKey == cellKey && RadioFold.known(sample.netType)) {
            if (start == null) {
                start = sample.tsMs
                useType = sample.netType
            }
            last = sample.tsMs
        } else {
            closeAt(sample.tsMs)
        }
    }

    private fun closeAt(endMs: Long) {
        val opened = start ?: return
        val type = useType
        if (type != null) uses += TowerUse(sim, TimeSpan(opened, maxOf(opened, endMs)), type)
        start = null
        useType = null
    }

    /** The uses so far, with [tail] added after the samples so far. A use that is still open ends at its last sample. */
    fun snapshot(tail: List<CellSample>): List<TowerUse> {
        val copy = TowerUseFold(sim, cellKey, ArrayList(uses), start, last, useType)
        for (sample in tail) copy.add(sample)
        copy.closeAt(copy.last)
        return copy.uses
    }
}

/**
 * The trust of one tower from this phone's own history. Pure, for tests.
 *
 * - The user marked it as trusted: [TowerTrust.TRUSTED]. The user's choice wins.
 * - The user marked it as untrusted: [TowerTrust.UNTRUSTED]. The user's choice wins.
 * - Named by a Suspicious or Threat incident ([linked]; an Info incident does not count): [TowerTrust.UNTRUSTED].
 * - Never seen: [TowerTrust.UNKNOWN].
 * - Familiar: seen at one place on at least [FAMILIAR_DAYS] separate days ([familiarDays]), so
 *   [TowerTrust.TRUSTED] (known). Otherwise [TowerTrust.NEW].
 */
internal fun towerTrust(
    userTrusted: Boolean,
    linked: Boolean,
    seen: Boolean,
    familiarDays: Int,
    userUntrusted: Boolean = false,
): TowerTrust = when {
    userUntrusted -> TowerTrust.UNTRUSTED
    userTrusted -> TowerTrust.TRUSTED
    linked -> TowerTrust.UNTRUSTED
    !seen -> TowerTrust.UNKNOWN
    familiarDays >= FAMILIAR_DAYS -> TowerTrust.TRUSTED
    else -> TowerTrust.NEW
}

/** Why [towerTrust] gives its value for the same inputs. Pure, for tests. */
internal fun towerTrustReason(
    userTrusted: Boolean,
    linked: Boolean,
    seen: Boolean,
    familiarDays: Int,
    userUntrusted: Boolean = false,
): TrustReason = when {
    userUntrusted -> TrustReason.USER_UNTRUSTED
    userTrusted -> TrustReason.USER_TRUSTED
    linked -> TrustReason.LINKED_INCIDENT
    !seen -> TrustReason.NOT_SEEN
    familiarDays >= FAMILIAR_DAYS -> TrustReason.FAMILIAR
    else -> TrustReason.NEW_CELL
}

/**
 * The most separate days on which the phone saw the cell at one place. A place is the geohash-7
 * cell of the sighting position; a day is the calendar day in [zone]. Sightings without a
 * position do not count. Pure, for tests.
 */
internal fun familiarDays(sightings: List<CellSighting>, zone: ZoneId): Int = sightings
    .mapNotNull { s ->
        val lat = s.lat ?: return@mapNotNull null
        val lon = s.lon ?: return@mapNotNull null
        val place = PlaceKeys.geohash(lat, lon, PlaceKeys.PRECISION) ?: return@mapNotNull null
        place to Instant.ofEpochMilli(s.tsMs).atZone(zone).toLocalDate()
    }
    .groupBy({ it.first }, { it.second })
    .maxOfOrNull { (_, days) -> days.toSet().size } ?: 0

/** True when the trust column of a tower holds the user's "trusted" choice. */
internal fun userTrusted(trust: String?): Boolean = TowerTrustJson.userTrusted(trust)

/** True when the trust column of a tower holds the user's "untrusted" choice. */
internal fun userUntrusted(trust: String?): Boolean = TowerTrustJson.userUntrusted(trust)

/** A cell is familiar at a place after this many separate days there. */
internal const val FAMILIAR_DAYS: Int = 3

/**
 * [TowerReader] on the stored serving cell samples, cell sightings, own tower rows and incidents.
 *
 * - [towers]: each serving cell of the span, with its position from the own tower row when
 *   NightJar has one (the cell position step fills it from own fixes). "New" keeps cells first
 *   seen in the span, "alerts" keeps cells linked to an incident. Each tower has its trust (see
 *   [towerTrust]), so a known tower shows as known. At most [MAX_TOWERS].
 * - [tower]: the record, the linked incidents and the uses of the last [USE_WINDOW_MS]. Only the
 *   "seen before" check runs here: it passes when NightJar saw the cell before the last day. The
 *   other checks are "not checked", never "pass". A key that is not valid gives null.
 */
class StoreTowerReader(
    private val samples: SampleStore,
    private val cells: CellStore,
    private val towers: TowerStore,
    private val incidents: IncidentStore,
    private val radio: LiveRadioState,
    private val clock: () -> Long,
    private val changes: TableChanges,
    private val refreshOn: Flow<Unit>,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) : TowerReader {

    private val familiarCache = ConcurrentHashMap<String, Pair<Long, Int>>()
    private val firstFixCache = ConcurrentHashMap<String, Pair<Double, Double>>()

    override fun tower(cellKey: String): Flow<TowerDetail?> {
        // One cache per collector: the uses of the last week are read once, then only the new rows.
        val cache = UseCache(cellKey)
        // A failed read emits nothing that round, so a failure never reads as "no tower".
        return changes.readsOnChange(ReadTables.TOWERS + ReadTables.SAMPLES + ReadTables.INCIDENT, refreshOn) {
            readTower(cellKey) { now -> cache.uses(now) }
        }
    }

    private class SimUses(val fold: TowerUseFold, var cursor: Long)

    /** The uses of one cell over the last [USE_WINDOW_MS], read once, then only the rows since. */
    private inner class UseCache(private val cellKey: String) {
        private val sims = HashMap<SimSlot, SimUses>()
        private var builtAtMs = 0L

        suspend fun uses(now: Long): List<TowerUse> {
            if (now < builtAtMs || now - builtAtMs >= StoreTimelineReader.REBUILD_MS) {
                sims.clear()
                builtAtMs = now
            }
            val fromMs = (now - USE_WINDOW_MS).coerceAtLeast(0L)
            val settledMs = (now - StoreTimelineReader.SETTLE_MS).coerceAtLeast(fromMs)
            val out = ArrayList<TowerUse>()
            for (sim in historySims(radio)) {
                val state = sims.getOrPut(sim) { SimUses(TowerUseFold(sim, cellKey), fromMs) }
                while (state.cursor < settledMs) {
                    val windowEnd = minOf(state.cursor + StoreTimelineReader.CHUNK_MS, settledMs)
                    val rows = samples.samples(sim, state.cursor, windowEnd - 1)
                        .filter { it.tsMs in state.cursor until windowEnd }
                        .sortedBy { it.tsMs }
                    for (row in rows) state.fold.add(row)
                    state.cursor = windowEnd
                }
                val tail = samples.samples(sim, settledMs, now).filter { it.tsMs >= settledMs }.sortedBy { it.tsMs }
                out += state.fold.snapshot(tail).filter { it.span.endMs >= fromMs }
            }
            return out
        }
    }

    override fun towers(filter: TowerFilter, span: TimeSpan): Flow<List<MapTower>> =
        changes.readsOnChange(ReadTables.TOWERS + ReadTables.SAMPLES + ReadTables.INCIDENT, refreshOn) {
            readTowers(filter, span)
        }

    private suspend fun readTowers(filter: TowerFilter, span: TimeSpan): List<MapTower> {
        val firstSeen = LinkedHashMap<String, CellSample>()
        for (sim in historySims(radio)) {
            // One row per cell, not every sample of the span.
            for (sample in samples.firstSightings(sim, span.startMs, span.endMs, MAX_CANDIDATES)) {
                val key = sample.cellKey ?: continue
                val prior = firstSeen[key]
                if (prior == null) {
                    if (firstSeen.size >= MAX_CANDIDATES) continue
                    firstSeen[key] = sample
                } else if (sample.tsMs < prior.tsMs) {
                    firstSeen[key] = sample
                }
            }
        }
        val linked = linkedTypes(span)
        val strong = strongCells(span)
        val out = ArrayList<MapTower>()
        for ((key, sample) in firstSeen.entries.sortedBy { it.value.tsMs }) {
            if (out.size >= MAX_TOWERS) break
            val ref = RadioFold.towerRef(key, sample.netType.takeIf { RadioFold.known(it) }) ?: continue
            val isLinked = key in linked.keys
            when (filter) {
                TowerFilter.ALL -> Unit
                TowerFilter.ALERTS -> if (!isLinked) continue
                TowerFilter.NEW -> if (seenBefore(key, span.startMs)) continue
            }
            val record = recordOf(key)
            val (trust, reason) = trustAndReason(key, record, key in strong, clock())
            val placed = placementOf(key, key, sample, record, sample.netType)
            out += MapTower(
                tower = ref.copy(trust = trust),
                lat = placed?.lat,
                lon = placed?.lon,
                rangeM = record?.rangeM?.takeIf { it >= 0 },
                linkedToIncident = isLinked,
                positionSource = placed?.source,
                positionUncertaintyM = placed?.uncertaintyM,
                sim = sample.sim,
                band = sample.band,
                seenFromMs = sample.tsMs,
                seenToMs = record?.lastSeenMs?.takeIf { it >= sample.tsMs },
                trustReason = reason,
                incidentType = linked[key],
            )
        }
        return out
    }

    private suspend fun readTower(cellKey: String, usesAt: suspend (Long) -> List<TowerUse>): TowerDetail? {
        if (!CellKeys.isValid(cellKey)) return null
        val now = clock()
        val uses = ArrayList(usesAt(now))
        val keyType = uses.lastOrNull()?.netType ?: CellKeys.toProto(cellKey)?.net_type?.takeIf { RadioFold.known(it) }
        val ref = RadioFold.towerRef(cellKey, keyType) ?: return null
        val linkedIncidentList = incidents.list(0L, now, MAX_INCIDENTS)
            .filter { incident -> incident.cells.any { CellKeys.fromProto(it) == cellKey } }
        val linked = linkedIncidentList.map { it.id }.distinct()
        val strongLinked = linkedIncidentList.any { it.verdict != Verdict.INFO }
        val seenBefore = seenBefore(cellKey, (now - DAY_MS).coerceAtLeast(0L))
        val checks = TrustCheckKind.entries.map { kind ->
            val result = when {
                kind == TrustCheckKind.SEEN_BEFORE && seenBefore -> CheckResult.PASS
                kind == TrustCheckKind.ENCRYPTION && linkedIncidentList.any { it.type == IncidentType.ENCRYPTION_OFF && it.verdict != Verdict.INFO } -> CheckResult.FAIL
                else -> CheckResult.NOT_CHECKED
            }
            TrustCheck(kind, result)
        }
        val record = recordOf(cellKey)
        val lastUse = uses.maxByOrNull { it.span.endMs }
        val sample = lastUse?.let { use ->
            samples.samples(use.sim, use.span.endMs, use.span.endMs).lastOrNull { it.cellKey == cellKey }
        }
        val placed = placementOf(cellKey, cellKey, sample, record, ref.netType)
        val (trust, reason) = trustAndReason(cellKey, record, strongLinked, now)
        return TowerDetail(
            tower = ref.copy(trust = trust),
            record = record,
            checks = checks,
            linkedIncidents = linked,
            uses = uses.sortedBy { it.span.startMs }.takeLast(MAX_TOWERS),
            positionUncertaintyM = placed?.uncertaintyM,
            position = placed?.let { MapPosition(it.lat, it.lon) },
            positionSource = placed?.source,
            trustReason = reason,
            incidentType = linkedIncidentList.maxByOrNull { it.startEpochMs }?.type,
            band = sample?.band,
        )
    }

    /** The cells that an incident of the span names, each with the newest incident type. */
    private suspend fun linkedTypes(span: TimeSpan): Map<String, IncidentType> {
        val out = HashMap<String, Pair<Long, IncidentType>>()
        for (incident in incidents.list(span.startMs, span.endMs, MAX_INCIDENTS)) {
            for (key in incident.cells.mapNotNull(CellKeys::fromProto)) {
                val prior = out[key]
                if (prior == null || incident.startEpochMs >= prior.first) out[key] = incident.startEpochMs to incident.type
            }
        }
        return out.mapValues { it.value.second }
    }

    /**
     * The cells that a Suspicious or Threat incident of the span names. An Info incident names a cell
     * too, but it does not make the cell untrusted.
     */
    private suspend fun strongCells(span: TimeSpan): Set<String> {
        val out = HashSet<String>()
        for (incident in incidents.list(span.startMs, span.endMs, MAX_INCIDENTS)) {
            if (incident.verdict == Verdict.INFO) continue
            incident.cells.mapNotNullTo(out, CellKeys::fromProto)
        }
        return out
    }

    private suspend fun seenBefore(cellKey: String, beforeMs: Long): Boolean =
        cells.get(cellKey, SIGHTING_LIMIT).any { it.tsMs < beforeMs }

    /**
     * The trust of [cellKey] at [nowMs]. The tower record or any stored sighting shows that the
     * phone saw it. Familiarity counts the positioned sightings of the last [FAMILIAR_WINDOW_MS];
     * the result is kept for [FAMILIAR_CACHE_MS], because it changes at most once a day.
     */
    private suspend fun trustOf(cellKey: String, record: TowerRecord?, linked: Boolean, nowMs: Long): TowerTrust =
        trustAndReason(cellKey, record, linked, nowMs).first

    private suspend fun trustAndReason(
        cellKey: String,
        record: TowerRecord?,
        linked: Boolean,
        nowMs: Long,
    ): Pair<TowerTrust, TrustReason> {
        val user = userTrusted(record?.trust)
        val untrusted = userUntrusted(record?.trust)
        if (user || untrusted || linked) {
            return towerTrust(user, linked, seen = true, familiarDays = 0, userUntrusted = untrusted) to
                towerTrustReason(user, linked, seen = true, familiarDays = 0, userUntrusted = untrusted)
        }
        val days = familiarDaysOf(cellKey, nowMs)
        val seen = record?.firstSeenMs != null || days > 0 || cells.get(cellKey, 1).isNotEmpty()
        return towerTrust(userTrusted = false, linked = false, seen = seen, familiarDays = days) to
            towerTrustReason(userTrusted = false, linked = false, seen = seen, familiarDays = days)
    }

    private suspend fun familiarDaysOf(cellKey: String, nowMs: Long): Int {
        familiarCache[cellKey]?.let { (atMs, days) -> if (nowMs - atMs in 0 until FAMILIAR_CACHE_MS) return days }
        val days = familiarDays(cells.history(cellKey, (nowMs - FAMILIAR_WINDOW_MS).coerceAtLeast(0L), nowMs), zone())
        if (familiarCache.size >= MAX_CACHED) familiarCache.clear()
        familiarCache[cellKey] = nowMs to days
        return days
    }

    /**
     * Where the map draws [cellKey]: the downloaded cell data when it has the tower, else an estimate
     * from the first fix of the phone with the cell (see [CellPlacement]). The own tower row is not
     * used as the position: it is the centroid of the fixes of the phone while the cell served it.
     */
    private suspend fun placementOf(
        key: String,
        ref: String,
        sample: CellSample?,
        record: TowerRecord?,
        netType: NetType?,
    ): PlacedCell? {
        val proto = CellKeys.toProto(key)
        val mcc = proto?.mcc?.toIntOrNull()
        val mnc = proto?.mnc?.toIntOrNull()
        val database = if (proto != null && mcc != null && mnc != null) {
            towers.databasePosition(proto.net_type, mcc, mnc, proto.tac_or_lac.toLong() and UINT32_MASK, proto.cell_id)
        } else {
            null
        }
        val anchor = if (database?.lat != null) null else firstFix(key) ?: record?.let { r ->
            r.lat?.let { lat -> r.lon?.let { lon -> lat to lon } }
        }
        return CellPlacement.place(
            CellPlacement.Input(
                cellKey = ref,
                netType = netType,
                databaseLat = database?.lat,
                databaseLon = database?.lon,
                databaseRangeM = database?.rangeM,
                anchorLat = anchor?.first,
                anchorLon = anchor?.second,
                timingAdvance = sample?.ta,
                signalDbm = sample?.rsrp,
            ),
        )
    }

    /** The position of the earliest positioned sighting of the cell. It never changes, so it is kept. */
    private suspend fun firstFix(cellKey: String): Pair<Double, Double>? {
        firstFixCache[cellKey]?.let { return it }
        val first = cells.history(cellKey, 0L, clock())
            .filter { it.lat != null && it.lon != null }
            .minByOrNull { it.tsMs } ?: return null
        val fix = (first.lat ?: return null) to (first.lon ?: return null)
        if (firstFixCache.size >= MAX_CACHED) firstFixCache.clear()
        firstFixCache[cellKey] = fix
        return fix
    }

    private suspend fun recordOf(cellKey: String): TowerRecord? {
        val proto = CellKeys.toProto(cellKey) ?: return null
        val mcc = proto.mcc.toIntOrNull() ?: return null
        val mnc = proto.mnc.toIntOrNull() ?: return null
        return towers.get(proto.net_type, mcc, mnc, proto.tac_or_lac.toLong() and UINT32_MASK, proto.cell_id)
    }

    companion object {
        const val MAX_TOWERS: Int = 500
        const val MAX_INCIDENTS: Int = 500
        const val USE_WINDOW_MS: Long = 7 * 24 * 3_600_000L
        private const val MAX_CANDIDATES: Int = 2 * MAX_TOWERS
        private const val DAY_MS: Long = 24 * 3_600_000L
        private const val SIGHTING_LIMIT: Int = 100
        private const val UINT32_MASK: Long = 0xFFFF_FFFFL

        /** Familiarity looks this far back. */
        const val FAMILIAR_WINDOW_MS: Long = 90L * 24 * 3_600_000L
        private const val FAMILIAR_CACHE_MS: Long = 3_600_000L
        private const val MAX_CACHED: Int = 4 * MAX_TOWERS
    }
}
