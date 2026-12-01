package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.service.platform.PrefCodec
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.api.TowerDao
import dev.nightjar.mast.store.api.TowerRow
import dev.nightjar.mast.context.twog.PlaceKeys
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.first
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One own position fix that matched a serving cell: the fix and the serving sample nearest in time.
 */
internal data class ServingFix(val simId: Long, val cellKey: String, val fix: LocationFixRow, val rsrp: Double?)

/**
 * A cell position: the centroid of own fixes, the spread of the fixes around it, and the number of
 * fixes in it.
 */
internal data class CellPosition(val lat: Double, val lon: Double, val rangeM: Double, val weight: Int)

/** The position math of [CellPositionEstimator]. Pure, for tests. */
internal object CellPositionMath {
    private const val EARTH_RADIUS_M = 6_371_008.8

    /** The oldest serving sample that a fix may pair with. */
    const val MAX_PAIR_AGE_MS: Long = 2 * 60_000L

    /** The great-circle distance in metres. */
    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val h = sin(dp / 2).let { it * it } + cos(p1) * cos(p2) * sin(dl / 2).let { it * it }
        return 2 * EARTH_RADIUS_M * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }

    /** The last index in [times] (ascending) that holds the same time as the one at [index]. */
    private fun lastWithSameTime(times: LongArray, index: Int): Int {
        var last = index
        while (last + 1 < times.size && times[last + 1] == times[index]) last++
        return last
    }

    /**
     * Pairs each fix with the serving sample of the same SIM that is in force at the fix time: the
     * newest sample at or before it. A sample is a step that holds until the next one. [samples]
     * must be in time order. A fix before the first sample, whose sample has no cell key, or whose
     * sample is more than [MAX_PAIR_AGE_MS] older (a gap lies between), is left out.
     */
    fun match(simId: Long, fixes: List<LocationFixRow>, samples: List<CellSampleRow>): List<ServingFix> {
        if (samples.isEmpty()) return emptyList()
        val times = LongArray(samples.size) { samples[it].tsMs }
        val out = ArrayList<ServingFix>()
        for (fix in fixes) {
            val found = times.binarySearch(fix.tsMs)
            val index = if (found >= 0) lastWithSameTime(times, found) else -found - 2
            val sample = samples.getOrNull(index) ?: continue
            if (fix.tsMs - sample.tsMs > MAX_PAIR_AGE_MS) continue
            val key = sample.cellKey ?: continue
            if (!CellKeys.isValid(key)) continue
            out += ServingFix(simId, key, fix, sample.rsrp)
        }
        return out
    }

    /**
     * The position after adding [fixes] to [old]. The old centroid counts as at most [maxOldWeight]
     * fixes, so a cell that moved (a new site with an old ID) moves its position over time. The
     * range is the larger of the old range and the farthest new fix from the new centroid, at
     * least the mean accuracy of the new fixes, and at most [maxRangeM].
     */
    fun merge(old: CellPosition?, fixes: List<LocationFixRow>, maxOldWeight: Int, maxRangeM: Double): CellPosition? {
        if (fixes.isEmpty()) return old
        val oldWeight = old?.weight?.coerceIn(0, maxOldWeight) ?: 0
        var sumLat = (old?.lat ?: 0.0) * oldWeight
        var sumLon = (old?.lon ?: 0.0) * oldWeight
        for (fix in fixes) {
            sumLat += fix.lat
            sumLon += fix.lon
        }
        val total = oldWeight + fixes.size
        val lat = sumLat / total
        val lon = sumLon / total
        val farthest = fixes.maxOf { distanceM(lat, lon, it.lat, it.lon) }
        val meanAccuracy = fixes.mapNotNull { it.accM }.takeIf { it.isNotEmpty() }?.average() ?: 0.0
        val range = maxOf(old?.rangeM ?: 0.0, farthest, meanAccuracy).coerceAtMost(maxRangeM)
        val weight = min(Int.MAX_VALUE.toLong(), (old?.weight ?: 0).toLong() + fixes.size).toInt()
        return CellPosition(lat, lon, range, weight)
    }
}

/**
 * Turns the stored own position fixes and the serving cell samples into cell positions.
 *
 * Each [run]:
 * 1. Reads the fixes after the last processed fix, at most [maxCatchUpMs] back, up to
 *    [settleMs] before now (so the samples around each fix are stored), in windows of [chunkMs].
 *    A fix with no accuracy or an accuracy worse than [MAX_ACCURACY_M] is not used.
 * 2. Pairs each fix with the serving sample of each SIM that is in force at the fix time (the newest
 *    sample at or before it).
 * 3. For each cell: adds a serving sighting with the fix position (one per place and day, at
 *    most [MAX_SIGHTINGS_PER_CELL] per window), moves the centroid of the `cells` row (the approximate
 *    position), and, for a cell with a global ID, the own `towers` row with the same position and
 *    the fix count.
 * 4. Stores the time of the last processed fix, so a fix is never counted twice.
 *
 * Only this phone's own history feeds the positions. Nothing here makes a network request.
 */
class CellPositionEstimator(
    private val locations: LocationDao,
    private val samples: SampleDao,
    private val cells: CellDao,
    private val towers: TowerDao,
    private val simIds: () -> Set<Long>,
    private val preferences: PreferenceStore,
    private val maxCatchUpMs: Long = DEFAULT_MAX_CATCH_UP_MS,
    private val settleMs: Long = DEFAULT_SETTLE_MS,
    private val chunkMs: Long = DEFAULT_CHUNK_MS,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private fun placeDayOf(fix: LocationFixRow): Pair<String?, LocalDate> =
        PlaceKeys.geohash(fix.lat, fix.lon, PlaceKeys.PRECISION) to
            Instant.ofEpochMilli(fix.tsMs).atZone(zone()).toLocalDate()

    /** The result of one run. */
    data class RunResult(val fixesRead: Int, val fixesMatched: Int, val cellsMoved: Int)

    /** Processes the fixes up to [nowMs] (wall clock). */
    suspend fun run(nowMs: Long): RunResult {
        val done = preferences.get(LAST_FIX_MS).first()
        val from = maxOf(done + 1, nowMs - maxCatchUpMs, 0L)
        val to = nowMs - settleMs
        if (to <= from) return RunResult(0, 0, 0)
        var read = 0
        var matched = 0
        var moved = 0
        var start = from
        while (start < to) {
            val end = minOf(to, start + chunkMs)
            val chunk = runChunk(start, end)
            read += chunk.fixesRead
            matched += chunk.fixesMatched
            moved += chunk.cellsMoved
            // The window [start, end) is done. A fix at end - 1 is the last one it can hold.
            preferences.set(LAST_FIX_MS, end - 1)
            start = end
        }
        return RunResult(read, matched, moved)
    }

    private suspend fun runChunk(fromMs: Long, toMs: Long): RunResult {
        val fixes = locations.fixes(fromMs, toMs).filter(::usable)
        if (fixes.isEmpty()) return RunResult(0, 0, 0)
        val pairs = ArrayList<ServingFix>()
        for (simId in simIds()) {
            // The newest sample before the window still holds at its start.
            val window = (listOfNotNull(samples.lastSampleBefore(simId, fromMs)) + samples.samples(simId, fromMs, toMs))
                .sortedBy { it.tsMs }
            pairs += CellPositionMath.match(simId, fixes, window)
        }
        var moved = 0
        for ((cellKey, group) in pairs.groupBy { it.cellKey }) {
            if (apply(cellKey, group)) moved++
        }
        return RunResult(fixes.size, pairs.size, moved)
    }

    /** Stores the fixes of one cell. Returns true when the cell has a position after it. */
    private suspend fun apply(cellKey: String, group: List<ServingFix>): Boolean {
        // One fix per time: two SIMs on the same cell share a fix.
        val fixes = group.distinctBy { it.fix.id to it.fix.tsMs }
        cells.insertSightings(
            // One positioned sighting per place (geohash-7) and calendar day: enough for the
            // familiar-cell rule and the incident location, and the table stays small.
            fixes.distinctBy { placeDayOf(it.fix) }.takeLast(MAX_SIGHTINGS_PER_CELL).map { pair ->
                CellSightingRow(
                    tsMs = pair.fix.tsMs,
                    simId = pair.simId,
                    cellKey = cellKey,
                    role = ROLE_SERVING,
                    rsrp = pair.rsrp,
                    lat = pair.fix.lat,
                    lon = pair.fix.lon,
                    accM = pair.fix.accM,
                )
            },
        )
        val cell = cells.cell(cellKey) ?: return false
        val tower = towerOf(cell)
        val old = positionOf(cell, tower)
        val next = CellPositionMath.merge(old, fixes.map { it.fix }, MAX_OLD_WEIGHT, MAX_RANGE_M) ?: return false
        // Read again just before the write, so a serving change written meanwhile keeps its counts.
        val current = cells.cell(cellKey) ?: cell
        cells.upsertCell(current.copy(approxLat = next.lat, approxLon = next.lon, approxAccM = next.rangeM))
        if (tower != null) {
            towers.upsertTower(
                tower.copy(
                    lat = next.lat,
                    lon = next.lon,
                    rangeM = next.rangeM.toInt(),
                    samples = next.weight,
                ),
            )
        } else {
            newTowerOf(cell, next)?.let { towers.upsertTower(it) }
        }
        return true
    }

    /** The own tower row of [cell], or null when the cell has no global ID or no row yet. */
    private suspend fun towerOf(cell: CellRow): TowerRow? {
        val key = TowerKeyOf.of(cell) ?: return null
        return towers.find(key.radio, key.mcc, key.mnc, key.area, key.cid, TowerRow.SOURCE_OWN)
    }

    /** A new own tower row for a cell with a global ID that has no row yet, or null. */
    private fun newTowerOf(cell: CellRow, position: CellPosition): TowerRow? {
        val key = TowerKeyOf.of(cell) ?: return null
        return TowerRow(
            source = TowerRow.SOURCE_OWN,
            radio = key.radio,
            mcc = key.mcc,
            mnc = key.mnc,
            area = key.area,
            cid = key.cid,
            lat = position.lat,
            lon = position.lon,
            rangeM = position.rangeM.toInt(),
            samples = position.weight,
            firstSeenMs = cell.firstSeenMs,
            lastSeenMs = cell.lastSeenMs,
        )
    }

    private fun positionOf(cell: CellRow, tower: TowerRow?): CellPosition? {
        val lat = cell.approxLat ?: return null
        val lon = cell.approxLon ?: return null
        // A cell position written before the fix count was kept counts as a few fixes.
        val weight = tower?.samples ?: UNKNOWN_OLD_WEIGHT
        return CellPosition(lat, lon, cell.approxAccM ?: 0.0, weight)
    }

    private fun usable(fix: LocationFixRow): Boolean {
        val acc = fix.accM ?: return false
        return acc.isFinite() && acc in 0.0..MAX_ACCURACY_M &&
            fix.lat in -90.0..90.0 && fix.lon in -180.0..180.0
    }

    companion object {
        /** The time of the last processed fix, in the app settings store. */
        val LAST_FIX_MS: PrefKey<Long> = PrefKey("towers.position_last_fix_ms", 0L, PrefCodec.LONG)

        const val DEFAULT_MAX_CATCH_UP_MS: Long = 24L * 3_600_000L
        const val DEFAULT_SETTLE_MS: Long = 60_000L
        const val DEFAULT_CHUNK_MS: Long = 3_600_000L

        /** Fixes less accurate than this are not used. */
        const val MAX_ACCURACY_M: Double = 150.0

        /** The old centroid counts as at most this many fixes. */
        const val MAX_OLD_WEIGHT: Int = 500

        /** The weight of a position with no fix count. */
        const val UNKNOWN_OLD_WEIGHT: Int = 5

        /** The largest range kept: the reach of a large 2G cell. */
        const val MAX_RANGE_M: Double = 35_000.0

        /** At most this many fix sightings per cell and run. */
        const val MAX_SIGHTINGS_PER_CELL: Int = 32

        const val ROLE_SERVING: String = "serving"
    }
}

/** The tower key of a `cells` row with a full global ID. */
internal data class TowerKeyOf(val radio: String, val mcc: Int, val mnc: Int, val area: Long, val cid: Long) {
    companion object {
        private val RADIOS = setOf("gsm", "umts", "lte", "nr")

        fun of(cell: CellRow): TowerKeyOf? {
            if (cell.netType !in RADIOS) return null
            val mcc = cell.mcc ?: return null
            val mnc = cell.mnc ?: return null
            val area = cell.tacLac ?: return null
            val cid = cell.cid ?: return null
            if (area < 0 || cid < 0) return null
            return TowerKeyOf(cell.netType, mcc, mnc, area, cid)
        }
    }
}
