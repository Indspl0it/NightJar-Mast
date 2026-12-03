package dev.nightjar.mast.app.wiring.readers

import dev.nightjar.mast.app.wiring.readmodels.LiveRadioState
import dev.nightjar.mast.app.wiring.readmodels.RadioFold
import dev.nightjar.mast.app.wiring.readmodels.readsOnChange
import dev.nightjar.mast.context.twog.PlaceKeys
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.entity.CellSighting
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.MapTower
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.core.api.read.TowerFilter
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.core.api.read.TowerRef
import dev.nightjar.mast.core.api.read.TowerTrust
import dev.nightjar.mast.core.api.read.TowerUse
import dev.nightjar.mast.core.api.read.TrustCheck
import dev.nightjar.mast.core.api.read.TrustCheckKind
import dev.nightjar.mast.core.api.read.TrustReason
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.store.CellStore
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.NeighbourEvidence
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.core.api.store.TowerKey
import dev.nightjar.mast.core.api.store.TowerStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.radio.TableChanges
import dev.nightjar.mast.ui.map.tower.TowerTrustJson
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs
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

/** One own position fix, as the distance check needs it. */
internal data class PhoneFix(
    val tsMs: Long,
    val lat: Double,
    val lon: Double,
    val accuracyM: Double?,
    val moving: Boolean,
)

/**
 * [TowerReader] on the stored serving cell samples, cell sightings, own tower rows and incidents.
 *
 * - [towers]: each serving cell of the span, with its position from the own tower row when
 *   NightJar has one (the cell position step fills it from own fixes). "New" keeps cells first
 *   seen in the span, "alerts" keeps cells linked to an incident. Each tower has its trust (see
 *   [towerTrust]), so a known tower shows as known. At most [MAX_TOWERS]. The records and the cell
 *   data positions of the list are read in a few batches, not one by one.
 * - [tower]: the record, the linked incidents and the uses of the last [USE_WINDOW_MS], and the
 *   trust checks (see [CellChecks]):
 *   - seen before: from the oldest sighting, so a cell with many sightings still finds its first one.
 *   - distance: the distance from the timing advance of the newest stored sample of the cell that has
 *     one, against the distance from the nearest own position fix to the cell position in the
 *     downloaded cell data. Without a timing advance, a fix or a cell data position it is "not checked".
 *   - neighbours: from the stored neighbour data of the serving cell.
 *   - encryption: fails on a Suspicious or Threat incident of a connection without encryption; on 5G
 *     it is a limit of the phone.
 *   - band: not a check. No profile holds the bands that a carrier uses, so the check list has no band
 *     row instead of a row that is never measured.
 *
 *   The channel number, physical cell identity, band and timing come from the stored samples of the
 *   cell, never from the cell key. A key that is not valid gives null.
 *
 * The reads run on [context] (an injected dispatcher), never on the collector's thread.
 */
class StoreTowerReader internal constructor(
    private val samples: SampleStore,
    private val cells: CellStore,
    private val towers: TowerStore,
    private val incidents: IncidentStore,
    private val radio: LiveRadioState,
    private val clock: () -> Long,
    private val changes: TableChanges,
    private val refreshOn: Flow<Unit>,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val context: CoroutineContext = EmptyCoroutineContext,
    private val fixes: suspend (fromMs: Long, toMs: Long) -> List<PhoneFix> = { _, _ -> emptyList() },
) : TowerReader {

    private val familiarCache = ConcurrentHashMap<String, Pair<Long, Int>>()
    private val firstFixCache = ConcurrentHashMap<String, Pair<Double, Double>>()

    override fun tower(cellKey: String): Flow<TowerDetail?> {
        // One cache per collector: the uses of the last week are read once, then only the new rows.
        val cache = UseCache(cellKey)
        // A failed read emits nothing that round, so a failure never reads as "no tower".
        return changes.readsOnChange(ReadTables.TOWERS + ReadTables.SAMPLES + ReadTables.INCIDENT, refreshOn, context) {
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

    // The list does not watch the sample tables: a new cell shows in the cell tables, and a sample of a
    // cell that is already listed changes nothing in the list. The SIM table stays, for a new SIM row.
    override fun towers(filter: TowerFilter, span: TimeSpan): Flow<List<MapTower>> =
        changes.readsOnChange(ReadTables.TOWER_LIST + ReadTables.INCIDENT, refreshOn, context) {
            readTowers(filter, span)
        }

    private class Candidate(val key: String, val sample: CellSample, val ref: TowerRef)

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
        val spanIncidents = incidents.list(span.startMs, span.endMs, MAX_INCIDENTS)
        val linked = linkedTypesOf(spanIncidents)
        val strong = strongCellsOf(spanIncidents)
        val kept = ArrayList<Candidate>()
        for ((key, sample) in firstSeen.entries.sortedBy { it.value.tsMs }) {
            if (kept.size >= MAX_TOWERS) break
            val ref = RadioFold.towerRef(key, sample.netType.takeIf { RadioFold.known(it) }) ?: continue
            when (filter) {
                TowerFilter.ALL -> Unit
                TowerFilter.ALERTS -> if (key !in linked.keys) continue
                TowerFilter.NEW -> if (firstSeenMsOf(key)?.let { it < span.startMs } == true) continue
            }
            kept += Candidate(key, sample, ref)
        }
        // One batch for all records and one for all cell data positions, not two reads for each tower.
        val towerKeys = kept.mapNotNull { towerKeyOf(it.key) }.distinct()
        val records = towers.getAll(towerKeys)
        val databases = towers.databasePositions(towerKeys)
        val now = clock()
        val out = ArrayList<MapTower>(kept.size)
        for (candidate in kept) {
            val key = candidate.key
            val sample = candidate.sample
            val towerKey = towerKeyOf(key)
            val record = towerKey?.let { records[it] }
            val database = towerKey?.let { databases[it] }
            val (trust, reason) = trustAndReason(key, record, key in strong, now)
            val timingType = timingTypeOf(key, sample.netType)
            val placed = placementOf(key, key, sample, record, timingType, database)
            out += MapTower(
                tower = candidate.ref.copy(trust = trust),
                lat = placed?.lat,
                lon = placed?.lon,
                rangeM = record?.rangeM?.takeIf { it >= 0 },
                linkedToIncident = key in linked.keys,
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

    /** The newest stored samples of one cell in the last use, and the facts that come from them. */
    private class CellSamples(
        val newest: CellSample?,
        val timing: CellSample?,
        val arfcn: Int?,
        val pci: Int?,
        val band: String?,
    )

    private suspend fun cellSamplesOf(use: TowerUse?, cellKey: String, timingType: NetType?): CellSamples {
        if (use == null) return CellSamples(null, null, null, null, null)
        // The window ends at the end of the use. For a use that a later cell closed, that time is the
        // first sample of the other cell, so the cell is matched by key and not by the exact time.
        val from = maxOf(use.span.startMs, use.span.endMs - SAMPLE_LOOKBACK_MS)
        val own = samples.samples(use.sim, from, use.span.endMs)
            .filter { it.cellKey == cellKey }
            .sortedBy { it.tsMs }
        return CellSamples(
            newest = own.lastOrNull(),
            timing = own.lastOrNull { CellPlacement.rawTimingDistanceM(timingType, it.ta) != null },
            arfcn = own.lastOrNull { it.arfcn != null }?.arfcn,
            pci = own.lastOrNull { it.pci != null }?.pci,
            band = own.lastOrNull { it.band != null }?.band,
        )
    }

    /** The own fix nearest to [tsMs] that is near enough in time to say where the phone was, or null. */
    private suspend fun fixNear(tsMs: Long): PhoneFix? =
        fixes((tsMs - FIX_MAX_GAP_MS).coerceAtLeast(0L), tsMs + FIX_MAX_GAP_MS)
            .filter { fix ->
                val gap = abs(fix.tsMs - tsMs)
                // A moving phone is somewhere else after a few seconds.
                gap <= (if (fix.moving) FIX_MOVING_GAP_MS else FIX_MAX_GAP_MS) &&
                    (fix.accuracyM == null || fix.accuracyM <= CellChecks.MAX_FIX_ACCURACY_M)
            }
            .minByOrNull { abs(it.tsMs - tsMs) }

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
        val record = recordOf(cellKey)
        val lastUse = uses.maxByOrNull { it.span.endMs }
        // The timing unit follows the cell, not the connection: an LTE anchor cell of a 5G connection
        // reports LTE steps.
        val timingType = timingTypeOf(cellKey, ref.netType)
        val found = cellSamplesOf(lastUse, cellKey, timingType)
        val database = databaseOf(cellKey)
        val fix = found.timing?.let { fixNear(it.tsMs) }
        val distance = CellChecks.distance(
            CellChecks.DistanceInput(
                netType = timingType,
                timingAdvance = found.timing?.ta,
                databaseLat = database?.lat,
                databaseLon = database?.lon,
                databaseRangeM = database?.rangeM,
                fixLat = fix?.lat,
                fixLon = fix?.lon,
                fixAccuracyM = fix?.accuracyM,
            ),
        )
        val firstSeen = listOfNotNull(firstSeenMsOf(cellKey), record?.firstSeenMs, uses.minOfOrNull { it.span.startMs }).minOrNull()
        val evidence = lastUse?.let { use ->
            samples.neighbourEvidence(
                use.sim,
                cellKey,
                maxOf(use.span.startMs, use.span.endMs - NEIGHBOUR_WINDOW_MS),
                use.span.endMs,
            )
        } ?: NeighbourEvidence.UNKNOWN
        // Every neighbour that Android or the modem logs report becomes a stored report. Stored samples
        // of the cell with no report in the same time mean the phone saw no neighbour then.
        val neighbourCount = CellChecks.neighbourCount(evidence, servingSampled = found.newest != null)
        val encryptionFailed = linkedIncidentList.any { it.type == IncidentType.ENCRYPTION_OFF && it.verdict != Verdict.INFO }
        // No band row: no profile says which bands a carrier uses, so the check would never be measured.
        val checks = listOf(
            TrustCheck(TrustCheckKind.SEEN_BEFORE, CellChecks.seenBefore(firstSeen, startOfDayMs(now))),
            TrustCheck(TrustCheckKind.DISTANCE, distance.result),
            TrustCheck(TrustCheckKind.NEIGHBOURS, CellChecks.neighbours(evidence)),
            TrustCheck(TrustCheckKind.ENCRYPTION, CellChecks.encryption(ref.netType, encryptionFailed)),
        )
        val placed = placementOf(cellKey, cellKey, found.newest, record, timingType, database, found.timing)
        val (trust, reason) = trustAndReason(cellKey, record, strongLinked, now)
        return TowerDetail(
            tower = ref.copy(trust = trust),
            record = record,
            checks = checks,
            linkedIncidents = linked,
            uses = uses.sortedBy { it.span.startMs }.takeLast(MAX_TOWERS),
            measuredDistanceM = distance.measuredM,
            claimedDistanceM = distance.claimedM,
            positionUncertaintyM = placed?.uncertaintyM,
            position = placed?.let { MapPosition(it.lat, it.lon) },
            positionSource = placed?.source,
            trustReason = reason,
            incidentType = linkedIncidentList.maxByOrNull { it.startEpochMs }?.type,
            band = found.band,
            arfcn = found.arfcn,
            pci = found.pci,
            neighbourCount = neighbourCount,
        )
    }

    /** The start of the local day of [nowMs]. Seen before passes for a cell first seen before it. */
    private fun startOfDayMs(nowMs: Long): Long {
        val z = zone()
        return Instant.ofEpochMilli(nowMs).atZone(z).toLocalDate().atStartOfDay(z).toInstant().toEpochMilli()
    }

    /** The cells that an incident of the list names, each with the newest incident type. */
    private fun linkedTypesOf(list: List<Incident>): Map<String, IncidentType> {
        val out = HashMap<String, Pair<Long, IncidentType>>()
        for (incident in list) {
            for (key in incident.cells.mapNotNull(CellKeys::fromProto)) {
                val prior = out[key]
                if (prior == null || incident.startEpochMs >= prior.first) out[key] = incident.startEpochMs to incident.type
            }
        }
        return out.mapValues { it.value.second }
    }

    /**
     * The cells that a Suspicious or Threat incident of the list names. An Info incident names a cell
     * too, but it does not make the cell untrusted.
     */
    private fun strongCellsOf(list: List<Incident>): Set<String> {
        val out = HashSet<String>()
        for (incident in list) {
            if (incident.verdict == Verdict.INFO) continue
            incident.cells.mapNotNullTo(out, CellKeys::fromProto)
        }
        return out
    }

    /**
     * When the phone first saw the cell. It reads the oldest sighting, so a cell with more sightings
     * than any list limit still gives its first time.
     */
    private suspend fun firstSeenMsOf(cellKey: String): Long? = cells.firstSighting(cellKey)?.tsMs

    /**
     * The trust of [cellKey] at [nowMs]. The tower record or any stored sighting shows that the
     * phone saw it. Familiarity counts the positioned sightings of the last [FAMILIAR_WINDOW_MS];
     * the result is kept for [FAMILIAR_CACHE_MS], because it changes at most once a day.
     */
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
     * [timing] is the newest sample with a usable timing advance, when there is one.
     */
    private suspend fun placementOf(
        key: String,
        ref: String,
        sample: CellSample?,
        record: TowerRecord?,
        netType: NetType?,
        database: TowerRecord?,
        timing: CellSample? = null,
    ): PlacedCell? {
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
                timingAdvance = (timing ?: sample)?.ta,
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

    private fun towerKeyOf(cellKey: String): TowerKey? {
        val proto = CellKeys.toProto(cellKey) ?: return null
        val mcc = proto.mcc.toIntOrNull() ?: return null
        val mnc = proto.mnc.toIntOrNull() ?: return null
        return TowerKey(proto.net_type, mcc, mnc, proto.tac_or_lac.toLong() and UINT32_MASK, proto.cell_id)
    }

    /** The unit of the timing advance of [cellKey]: the network type of the cell, else [fallback]. */
    private fun timingTypeOf(cellKey: String, fallback: NetType?): NetType? =
        CellKeys.toProto(cellKey)?.net_type?.takeIf { RadioFold.known(it) } ?: fallback

    private suspend fun recordOf(cellKey: String): TowerRecord? {
        val key = towerKeyOf(cellKey) ?: return null
        return towers.get(key.radio, key.mcc, key.mnc, key.area, key.cid)
    }

    private suspend fun databaseOf(cellKey: String): TowerRecord? {
        val key = towerKeyOf(cellKey) ?: return null
        return towers.databasePosition(key.radio, key.mcc, key.mnc, key.area, key.cid)
    }

    companion object {
        const val MAX_TOWERS: Int = 500
        const val MAX_INCIDENTS: Int = 500
        const val USE_WINDOW_MS: Long = 7 * 24 * 3_600_000L
        private const val MAX_CANDIDATES: Int = 2 * MAX_TOWERS
        private const val UINT32_MASK: Long = 0xFFFF_FFFFL

        /** The stored samples of the cell that the screen reads: the last this long of the last use. */
        internal const val SAMPLE_LOOKBACK_MS: Long = 10 * 60_000L

        /** The stored neighbour reports that the neighbours check reads: the last this long of the last use. */
        internal const val NEIGHBOUR_WINDOW_MS: Long = 10 * 60_000L

        /** A fix further than this from the timing sample says nothing about where the phone was. */
        internal const val FIX_MAX_GAP_MS: Long = 2 * 60_000L

        /** The same, for a fix that marks the phone as moving. */
        internal const val FIX_MOVING_GAP_MS: Long = 10_000L

        /** Familiarity looks this far back. */
        const val FAMILIAR_WINDOW_MS: Long = 90L * 24 * 3_600_000L
        private const val FAMILIAR_CACHE_MS: Long = 3_600_000L
        private const val MAX_CACHED: Int = 4 * MAX_TOWERS
    }
}
