package dev.nightjar.mast.store.towers.area

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max

/**
 * Groups cells into cell sites.
 *
 * Rules, applied in this order:
 * 1. LTE cells of one operator with the same eNB ID (ECI >> 8, 3GPP TS 36.413) form one site. An
 *    ECI outside 0..2^28-1 has no valid eNB ID, so that cell is grouped by position instead.
 * 2. Every other cell, in tower ID order, joins the nearest site of the same operator whose
 *    centre is within [SAME_SITE_M] (50 m) of the cell. An NR gNB ID has an operator-specific
 *    length, so NR cells are always grouped by position. GSM and UMTS cells too.
 * 3. A cell with no site in reach starts a new position site. Its centre stays at that first cell,
 *    so a chain of cells can never stretch one site along a street.
 *
 * The result is deterministic: the same cells give the same sites, ordered by key.
 */
internal object SiteGrouper {
    /** The largest distance between a cell and the centre of its site. */
    const val SAME_SITE_M: Double = 50.0

    private const val MAX_ECI: Long = (1L shl 28) - 1L
    private const val METRES_PER_DEGREE: Double = 111_320.0

    fun group(cells: List<SiteCell>): List<CellSite> {
        if (cells.isEmpty()) return emptyList()
        val sorted = cells.sortedBy { it.towerId }
        val builders = LinkedHashMap<String, Builder>()

        // 1. LTE eNB sites.
        val positional = ArrayList<SiteCell>()
        for (cell in sorted) {
            val enb = enbIdOf(cell)
            if (enb == null) {
                positional += cell
                continue
            }
            val key = "lte:${cell.mcc}-${cell.mnc}:enb:$enb"
            builders.getOrPut(key) { Builder(key, SiteGrouping.LTE_ENB, cell.mcc, cell.mnc, enb, cell) }.add(cell)
        }

        // 2. and 3. Position sites, with a grid of SAME_SITE_M buckets for the lookup.
        val grid = Grid(sorted)
        for (b in builders.values) grid.put(b)
        for (cell in positional) {
            val near = grid.nearest(cell)
            if (near != null) {
                near.add(cell)
            } else {
                val key = "pos:${cell.mcc}-${cell.mnc}:${cell.towerId}"
                val b = Builder(key, SiteGrouping.POSITION, cell.mcc, cell.mnc, null, cell)
                b.add(cell)
                builders[key] = b
                grid.put(b)
            }
        }
        return builders.values.map { it.build() }.sortedBy { it.key }
    }

    /** The eNB ID of an LTE cell, or null for another radio or an ECI out of range. */
    fun enbIdOf(cell: SiteCell): Long? {
        if (cell.radio != "lte") return null
        if (cell.cid < 0L || cell.cid > MAX_ECI) return null
        return cell.cid shr 8
    }

    /** One site under construction. The anchor sets the grid bucket and the centre of a position site. */
    private class Builder(
        val key: String,
        val grouping: SiteGrouping,
        val mcc: Int,
        val mnc: Int,
        val enbId: Long?,
        anchor: SiteCell,
    ) {
        val cells = ArrayList<SiteCell>()
        var anchorLat: Double = anchor.lat
        var anchorLon: Double = anchor.lon

        // The centre used for joining: the anchor for a position site, the mean for an eNB site.
        var centreLat: Double = anchor.lat
        var centreLon: Double = anchor.lon

        fun add(cell: SiteCell) {
            cells += cell
            if (grouping == SiteGrouping.LTE_ENB) {
                centreLat = cells.sumOf { it.lat } / cells.size
                centreLon = meanLon(cells.map { it.lon })
                anchorLat = centreLat
                anchorLon = centreLon
            }
        }

        fun build(): CellSite {
            val ordered = cells.sortedBy { it.towerId }
            val used = when {
                ordered.any { it.used == true } -> true
                ordered.all { it.used == false } -> false
                else -> null
            }
            return CellSite(
                key = key,
                grouping = grouping,
                mcc = mcc,
                mnc = mnc,
                enbId = enbId,
                lat = ordered.sumOf { it.lat } / ordered.size,
                lon = meanLon(ordered.map { it.lon }),
                cells = ordered,
                radios = ordered.mapTo(sortedSetOf()) { it.radio },
                bands = ordered.mapNotNullTo(sortedSetOf()) { it.band },
                used = used,
                firstSeenMs = ordered.mapNotNull { it.firstSeenMs }.minOrNull(),
                lastSeenMs = ordered.mapNotNull { it.lastSeenMs }.maxOrNull(),
            )
        }
    }

    /**
     * Buckets of at least [SAME_SITE_M] in each direction. The longitude bucket width uses the
     * smallest cosine of the latitudes present, so a bucket is never narrower than 50 m, and a
     * 3 x 3 bucket search finds every site within 50 m.
     */
    private class Grid(cells: List<SiteCell>) {
        private val latStep = SAME_SITE_M / METRES_PER_DEGREE
        private val lonStep: Double
        private val buckets = HashMap<Long, MutableList<Builder>>()

        init {
            val maxAbsLat = cells.maxOf { abs(it.lat) }
            val minCos = max(cos(Math.toRadians(maxAbsLat)), TowerAreaQuery.MIN_COS)
            lonStep = SAME_SITE_M / (METRES_PER_DEGREE * minCos)
        }

        fun put(b: Builder) {
            buckets.getOrPut(keyOf(row(b.anchorLat), col(b.anchorLon))) { ArrayList() }.add(b)
        }

        fun nearest(cell: SiteCell): Builder? {
            val r = row(cell.lat)
            val c = col(cell.lon)
            var best: Builder? = null
            var bestDistance = Double.MAX_VALUE
            // Two columns each way: the last column before the 180th meridian can be narrower.
            for (dr in -1..1) {
                for (dc in -2..2) {
                    val list = buckets[keyOf(r + dr, wrapCol(c + dc))] ?: continue
                    for (b in list) {
                        if (b.mcc != cell.mcc || b.mnc != cell.mnc) continue
                        val d = TowerAreaQuery.distanceM(cell.lat, cell.lon, b.centreLat, b.centreLon)
                        // Ties go to the lower key, so the result does not depend on map order.
                        if (d <= SAME_SITE_M && (d < bestDistance || (d == bestDistance && b.key < (best?.key ?: "")))) {
                            best = b
                            bestDistance = d
                        }
                    }
                }
            }
            return best
        }

        // Columns around the globe. A longitude of exactly 180 wraps to column 0, the same as -180.
        private val cols: Long = ceil(360.0 / lonStep).toLong().coerceAtLeast(1L)

        private fun row(lat: Double): Long = floor((lat + 90.0) / latStep).toLong()

        private fun col(lon: Double): Long = Math.floorMod(floor((lon + 180.0) / lonStep).toLong(), cols)

        private fun wrapCol(c: Long): Long = Math.floorMod(c, cols)

        private fun keyOf(r: Long, c: Long): Long = r * cols + Math.floorMod(c, cols)
    }

    /** The mean longitude, correct across the 180th meridian. */
    private fun meanLon(lons: List<Double>): Double {
        if (lons.isEmpty()) return 0.0
        val first = lons.first()
        // Shift every value into first-180..first+180, average, then wrap back.
        val mean = lons.sumOf { lon ->
            var x = lon
            while (x - first > 180.0) x -= 360.0
            while (first - x > 180.0) x += 360.0
            x
        } / lons.size
        var m = mean
        while (m > 180.0) m -= 360.0
        while (m < -180.0) m += 360.0
        return m
    }
}
