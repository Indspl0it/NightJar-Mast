package dev.nightjar.mast.correlation.group

import dev.nightjar.mast.core.api.model.CellKeys
import nightjar.contract.v1.CellKey
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One position fix that this phone took while one cell served it.
 *
 * @property latitudeDeg latitude in degrees, from -90 to 90.
 * @property longitudeDeg longitude in degrees, from -180 to 180.
 * @property accuracyM the horizontal accuracy radius in metres, or null when it is not known.
 */
public data class PositionFix(
    public val latitudeDeg: Double,
    public val longitudeDeg: Double,
    public val accuracyM: Double?,
)

/**
 * Gives the position fixes that this phone took while a cell served it.
 *
 * Only this phone's own history feeds this source. No public tower list ever feeds it.
 * [TowerClusterer] calls it on the caller thread without holding any lock, for each lookup of a
 * cell that has no site yet. It can read storage, but it must return in bounded time.
 */
public fun interface ServingFixSource {
    /**
     * Returns the fixes taken while the cell with the canonical key [cellKey] served this phone,
     * most recent first. An empty list means that there are no fixes.
     */
    public fun fixesWhileServing(cellKey: String): List<PositionFix>
}

/**
 * Limits for [TowerClusterer].
 *
 * @property siteRadiusM 5G cells share a site only when all their fixes lie within this distance
 *   of each other. A fix whose accuracy is not known or is worse than this distance is not used.
 * @property maxNrCells the most 5G cells that keep a site. The oldest assignment goes first.
 * @property maxCellsPerSite the most 5G cells in one site.
 * @property maxFixesPerCell the most fixes used for one 5G cell.
 */
public data class ClusterConfig(
    public val siteRadiusM: Double = DEFAULT_SITE_RADIUS_M,
    public val maxNrCells: Int = DEFAULT_MAX_NR_CELLS,
    public val maxCellsPerSite: Int = DEFAULT_MAX_CELLS_PER_SITE,
    public val maxFixesPerCell: Int = DEFAULT_MAX_FIXES_PER_CELL,
) {
    init {
        require(siteRadiusM.isFinite() && siteRadiusM > 0.0) { "The site radius must be a positive distance: $siteRadiusM" }
        require(maxNrCells >= 1) { "At least one 5G cell must fit: $maxNrCells" }
        require(maxCellsPerSite >= 1) { "At least one cell must fit in a site: $maxCellsPerSite" }
        require(maxFixesPerCell >= 1) { "At least one fix per cell must be used: $maxFixesPerCell" }
    }

    public companion object {
        public const val DEFAULT_SITE_RADIUS_M: Double = 50.0
        public const val DEFAULT_MAX_NR_CELLS: Int = 2048
        public const val DEFAULT_MAX_CELLS_PER_SITE: Int = 16
        public const val DEFAULT_MAX_FIXES_PER_CELL: Int = 32
    }
}

/**
 * Counters of [TowerClusterer].
 *
 * @property nrCellsWithSite the 5G cells that have a site now.
 * @property nrSites the 5G sites now.
 * @property evictedNrCells the 5G cells that lost their site because the cell limit was reached.
 * @property fixLookupFailures the fix lookups that failed. Each failure gave the cell its own cluster.
 */
public data class ClusterStats(
    public val nrCellsWithSite: Int,
    public val nrSites: Int,
    public val evictedNrCells: Long,
    public val fixLookupFailures: Long,
)

/**
 * Gives the tower cluster key of a serving cell.
 *
 * - LTE: PLMN and the eNodeB part of the ECI (`ECI >> 8`).
 * - 5G: PLMN and a site. 5G cells of one PLMN share a site only when this phone's own fixes,
 *   taken while each cell served it, all lie within [ClusterConfig.siteRadiusM] of each other.
 *   A 5G cell without such fixes is its own cluster.
 * - GSM and UMTS: PLMN, location area code and cell ID, so each cell is its own cluster.
 *
 * A cell without a PLMN, a cell ID out of its range, a satellite cell or an absent cell has no
 * cluster key (null). Unknown never joins a known cluster.
 *
 * A 5G site, once given, stays with its cell until the cell limit removes it. The same calls in
 * the same order give the same keys. This class is safe to call from many threads.
 */
public class TowerClusterer(
    private val fixes: ServingFixSource,
    private val config: ClusterConfig = ClusterConfig(),
) {
    private class Member(val cellKey: String, val fixes: List<PositionFix>)

    private class Site(val plmn: String, val anchorNci: Long, val clusterKey: String) {
        val members: MutableList<Member> = ArrayList()
    }

    private val lock = Any()

    // Insertion order, so the oldest assignment is evicted first and iteration is deterministic.
    private val siteOfCell = LinkedHashMap<String, Site>()
    private val sites = LinkedHashMap<String, Site>()
    private var evictedNrCells = 0L
    private var fixLookupFailures = 0L

    /** Returns the cluster key of [cell], or null when the cell has no known cluster. */
    public fun clusterOf(cell: CellKey?): String? {
        if (cell == null) return null
        val canonical = CellKeys.fromProto(cell) ?: return null
        // The local form (no PLMN) has no cluster.
        if (cell.mcc.isEmpty() || cell.mnc.isEmpty()) return null
        val plmn = "${cell.mcc}-${cell.mnc}"
        val areaCode = cell.tac_or_lac.toLong() and UINT32_MASK
        val cid = cell.cell_id
        return when (canonical.substringBefore(':')) {
            "lte" -> if (cid in 0..MAX_ECI) "lte:$plmn:enb:${cid shr ENB_SHIFT}" else null
            "gsm" -> if (areaCode <= MAX_LAC && cid in 0..MAX_GSM_CI) "gsm:$plmn:cell:$areaCode:$cid" else null
            "umts" -> if (areaCode <= MAX_LAC && cid in 0..MAX_UMTS_CID) "umts:$plmn:cell:$areaCode:$cid" else null
            "nr" -> if (cid in 0..MAX_NCI) nrCluster(plmn, canonical, cid) else null
            // Satellite cells have no cluster rule, so they stay unknown.
            else -> null
        }
    }

    /** Returns the current counters. */
    public fun stats(): ClusterStats = synchronized(lock) {
        ClusterStats(siteOfCell.size, sites.size, evictedNrCells, fixLookupFailures)
    }

    private fun nrCluster(plmn: String, cellKey: String, nci: Long): String {
        val own = "nr:$plmn:cell:$nci"
        synchronized(lock) { siteOfCell[cellKey]?.let { return it.clusterKey } }
        // The fix lookup can read storage, so it runs without the lock.
        val usable = usableFixes(cellKey)
        if (usable.isEmpty()) return own
        synchronized(lock) {
            // Another thread can have given this cell a site while the lock was free.
            siteOfCell[cellKey]?.let { return it.clusterKey }
            evictIfFull()
            val joinable = sites.values
                .filter { site ->
                    site.plmn == plmn &&
                        site.members.size < config.maxCellsPerSite &&
                        site.members.all { member -> allWithin(member.fixes, usable) }
                }
                .minByOrNull { it.anchorNci }
            val target = joinable ?: run {
                val key = "nr:$plmn:site:$nci"
                // A site anchored on this cell outlived the cell, and the cell no longer fits it.
                if (sites.containsKey(key)) return own
                Site(plmn, nci, key).also { sites[key] = it }
            }
            target.members.add(Member(cellKey, usable))
            siteOfCell[cellKey] = target
            return target.clusterKey
        }
    }

    private fun usableFixes(cellKey: String): List<PositionFix> {
        val raw = try {
            fixes.fixesWhileServing(cellKey)
        } catch (e: RuntimeException) {
            // A failed lookup is unknown evidence: the cell keeps its own cluster.
            synchronized(lock) { fixLookupFailures++ }
            return emptyList()
        }
        return raw.asSequence().filter { it.isUsable() }.take(config.maxFixesPerCell).toList()
    }

    private fun PositionFix.isUsable(): Boolean {
        val accuracy = accuracyM ?: return false
        return latitudeDeg.isFinite() && latitudeDeg in -MAX_LATITUDE..MAX_LATITUDE &&
            longitudeDeg.isFinite() && longitudeDeg in -MAX_LONGITUDE..MAX_LONGITUDE &&
            accuracy.isFinite() && accuracy >= 0.0 && accuracy <= config.siteRadiusM
    }

    private fun allWithin(a: List<PositionFix>, b: List<PositionFix>): Boolean =
        a.all { fa -> b.all { fb -> distanceM(fa, fb) <= config.siteRadiusM } }

    private fun evictIfFull() {
        while (siteOfCell.size >= config.maxNrCells) {
            val eldestKey = siteOfCell.keys.firstOrNull() ?: return
            val site = siteOfCell.remove(eldestKey) ?: return
            site.members.removeAll { it.cellKey == eldestKey }
            if (site.members.isEmpty()) sites.remove(site.clusterKey)
            evictedNrCells++
        }
    }

    internal companion object {
        private const val UINT32_MASK: Long = 0xFFFF_FFFFL
        private const val ENB_SHIFT: Int = 8
        const val MAX_ECI: Long = 0x0FFF_FFFFL
        const val MAX_NCI: Long = 0xF_FFFF_FFFFL
        const val MAX_LAC: Long = 0xFFFFL
        const val MAX_GSM_CI: Long = 0xFFFFL
        const val MAX_UMTS_CID: Long = 0x0FFF_FFFFL
        private const val MAX_LATITUDE: Double = 90.0
        private const val MAX_LONGITUDE: Double = 180.0
        private const val EARTH_RADIUS_M: Double = 6_371_008.8

        /** Returns the great-circle distance between [a] and [b], in metres. */
        fun distanceM(a: PositionFix, b: PositionFix): Double {
            val lat1 = Math.toRadians(a.latitudeDeg)
            val lat2 = Math.toRadians(b.latitudeDeg)
            val dLat = lat2 - lat1
            val dLon = Math.toRadians(b.longitudeDeg - a.longitudeDeg)
            val sinLat = sin(dLat / 2)
            val sinLon = sin(dLon / 2)
            val h = sinLat * sinLat + cos(lat1) * cos(lat2) * sinLon * sinLon
            return 2 * EARTH_RADIUS_M * asin(sqrt(min(1.0, h)))
        }
    }
}
