package dev.nightjar.mast.store.towers.area

import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.TowerDao
import dev.nightjar.mast.store.api.TowerRow
import kotlinx.coroutines.CancellationException
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Returns the towers of a map area from this phone's own history, grouped into cell sites.
 *
 * Rules:
 * - Only own-history towers ([TowerRow.SOURCE_OWN]) with a position count. No external tower data
 *   exists.
 * - The box query uses the tower geo index (`idx_towers_geo`) through [TowerDao.inBox]. A box that
 *   crosses the 180th meridian is two box queries.
 * - The operator filter keeps towers whose MCC and MNC match one entry. A null filter keeps every
 *   operator. An empty filter keeps none.
 * - Grouping (see [SiteGrouper]): LTE cells of one operator with the same eNB ID (ECI >> 8) form a
 *   site. Other cells join the nearest site of the same operator within 50 m, or start a new site.
 * - "Used" comes from the cell history: a cell that served this phone at least once is used. The
 *   history is read once per tracking or location area, at most [MAX_AREA_LOOKUPS] areas. Cells
 *   without history show "not known", never "not used".
 * - At most [MAX_TOWERS] towers are grouped. The rest are counted in [AreaResult.skippedTowers].
 *
 * @param towers The tower table.
 * @param cells The cell table.
 */
class TowerAreaQuery(
    private val towers: TowerDao,
    private val cells: CellDao,
) {
    /** The sites inside [box], for the operators in [operators] (null = all). */
    suspend fun query(box: GeoBox, operators: Set<OperatorFilter>? = null): AreaResult {
        if (operators != null && operators.isEmpty()) return AreaResult(emptyList(), 0, false, false)
        val rows = if (box.crossesAntimeridian) {
            towers.inBox(box.south, box.west, box.north, 180.0) + towers.inBox(box.south, -180.0, box.north, box.east)
        } else {
            towers.inBox(box.south, box.west, box.north, box.east)
        }
        return build(rows.distinctBy { it.id }, operators) { lat, lon -> box.contains(lat, lon) }
    }

    /**
     * The sites within [radiusM] metres of ([lat], [lon]), for the operators in [operators]
     * (null = all). The radius is 1 m to 50 km.
     */
    suspend fun queryCircle(lat: Double, lon: Double, radiusM: Double, operators: Set<OperatorFilter>? = null): AreaResult {
        require(lat.isFinite() && lat in -90.0..90.0) { "The latitude must be in -90..90." }
        require(lon.isFinite() && lon in -180.0..180.0) { "The longitude must be in -180..180." }
        require(radiusM.isFinite() && radiusM in 1.0..MAX_RADIUS_M) { "The radius must be 1 m to 50 km." }
        if (operators != null && operators.isEmpty()) return AreaResult(emptyList(), 0, false, false)
        val dLat = Math.toDegrees(radiusM / EARTH_RADIUS_M)
        val south = max(-90.0, lat - dLat)
        val north = min(90.0, lat + dLat)
        val cosLat = max(cos(Math.toRadians(max(abs(south), abs(north)))), MIN_COS)
        val dLon = min(180.0, dLat / cosLat)
        val box = if (dLon >= 180.0) {
            GeoBox(south, -180.0, north, 180.0)
        } else {
            GeoBox(south, wrapLon(lon - dLon), north, wrapLon(lon + dLon))
        }
        val rows = if (box.crossesAntimeridian) {
            towers.inBox(box.south, box.west, box.north, 180.0) + towers.inBox(box.south, -180.0, box.north, box.east)
        } else {
            towers.inBox(box.south, box.west, box.north, box.east)
        }
        return build(rows.distinctBy { it.id }, operators) { tLat, tLon -> distanceM(lat, lon, tLat, tLon) <= radiusM }
    }

    private suspend fun build(
        rows: List<TowerRow>,
        operators: Set<OperatorFilter>?,
        inside: (Double, Double) -> Boolean,
    ): AreaResult {
        var skipped = 0
        val kept = ArrayList<TowerRow>()
        for (row in rows.sortedBy { it.id }) {
            val lat = row.lat
            val lon = row.lon
            when {
                row.source != TowerRow.SOURCE_OWN -> skipped++
                lat == null || lon == null || !lat.isFinite() || !lon.isFinite() -> skipped++
                row.radio !in RADIOS -> skipped++
                operators != null && operatorOf(row.mcc, row.mnc) !in operators -> Unit
                !inside(lat, lon) -> Unit
                else -> kept += row
            }
        }
        val truncated = kept.size > MAX_TOWERS
        if (truncated) {
            skipped += kept.size - MAX_TOWERS
            while (kept.size > MAX_TOWERS) kept.removeAt(kept.size - 1)
        }
        val history = readHistory(kept)
        val siteCells = kept.map { row ->
            // No cell row (area not read, read error, or no history row) means "not known".
            val cell = history.cells[CellMatch(row.radio, row.mcc, row.mnc, row.area, row.cid)]
            SiteCell(
                towerId = row.id,
                radio = row.radio,
                mcc = row.mcc,
                mnc = row.mnc,
                area = row.area,
                cid = row.cid,
                lat = row.lat ?: 0.0,
                lon = row.lon ?: 0.0,
                band = cell?.band?.takeIf { it.isNotBlank() },
                used = if (cell != null) cell.servingCount > 0 else null,
                firstSeenMs = row.firstSeenMs,
                lastSeenMs = row.lastSeenMs,
                trust = row.trust,
            )
        }
        return AreaResult(
            sites = SiteGrouper.group(siteCells),
            skippedTowers = skipped,
            truncated = truncated,
            historyMissing = history.missing || siteCells.any { it.used == null },
        )
    }

    private suspend fun readHistory(rows: List<TowerRow>): History {
        val areas = rows.asSequence().map { AreaKey(it.mcc, it.mnc, it.area) }.distinct().toList()
        val out = HashMap<CellMatch, CellRow>()
        var missing = areas.size > MAX_AREA_LOOKUPS
        for (area in areas.take(MAX_AREA_LOOKUPS)) {
            val list = try {
                cells.cellsByArea(area.mcc, area.mnc, area.area)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                missing = true
                continue
            }
            for (cell in list) {
                val cid = cell.cid ?: continue
                out[CellMatch(cell.netType, area.mcc, area.mnc, area.area, cid)] = cell
            }
        }
        return History(out, missing)
    }

    private data class AreaKey(val mcc: Int, val mnc: Int, val area: Long)

    private data class CellMatch(val radio: String, val mcc: Int, val mnc: Int, val area: Long, val cid: Long)

    private class History(val cells: Map<CellMatch, CellRow>, val missing: Boolean)

    companion object {
        /** The most towers grouped per query. */
        const val MAX_TOWERS: Int = 50_000

        /** The most areas whose cell history is read per query. */
        const val MAX_AREA_LOOKUPS: Int = 512

        /** The largest circle radius: 50 km. */
        const val MAX_RADIUS_M: Double = 50_000.0

        /** The radios that a tower row can have. */
        val RADIOS: Set<String> = setOf("gsm", "umts", "lte", "nr")

        internal const val EARTH_RADIUS_M: Double = 6_371_008.8
        internal const val MIN_COS: Double = 0.01

        /** The great-circle distance in metres. */
        internal fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val p1 = Math.toRadians(lat1)
            val p2 = Math.toRadians(lat2)
            val dp = p2 - p1
            val dl = Math.toRadians(lon2 - lon1)
            val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            return 2 * EARTH_RADIUS_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
        }

        private fun wrapLon(lon: Double): Double {
            var x = lon
            while (x > 180.0) x -= 360.0
            while (x < -180.0) x += 360.0
            return x
        }

        /** Returns the filter entry for a tower row, or null when the codes are out of range. */
        private fun operatorOf(mcc: Int, mnc: Int): OperatorFilter? =
            if (mcc in 0..999 && mnc in 0..999) OperatorFilter(mcc, mnc) else null
    }
}
