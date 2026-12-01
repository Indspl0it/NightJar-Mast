package dev.nightjar.mast.store.towers.area

/**
 * A map area in degrees. [west] greater than [east] means the box crosses the 180th meridian.
 *
 * @property south The southern edge, -90..90.
 * @property west The western edge, -180..180.
 * @property north The northern edge, [south]..90.
 * @property east The eastern edge, -180..180.
 */
data class GeoBox(val south: Double, val west: Double, val north: Double, val east: Double) {
    init {
        require(south.isFinite() && west.isFinite() && north.isFinite() && east.isFinite()) {
            "A box edge must be a finite number."
        }
        require(south in -90.0..90.0 && north in -90.0..90.0) { "A latitude must be in -90..90." }
        require(west in -180.0..180.0 && east in -180.0..180.0) { "A longitude must be in -180..180." }
        require(south <= north) { "The southern edge must not be north of the northern edge." }
    }

    /** True when the box crosses the 180th meridian. */
    val crossesAntimeridian: Boolean get() = west > east

    /** True when ([lat], [lon]) is inside the box, edges included. */
    fun contains(lat: Double, lon: Double): Boolean {
        if (lat < south || lat > north) return false
        return if (crossesAntimeridian) lon >= west || lon <= east else lon in west..east
    }
}

/**
 * One operator in the area filter.
 *
 * Tower rows store MCC and MNC as numbers, so "01" and "001" are the same operator here.
 *
 * @property mcc The mobile country code, 0..999.
 * @property mnc The mobile network code, 0..999.
 */
data class OperatorFilter(val mcc: Int, val mnc: Int) {
    init {
        require(mcc in 0..999 && mnc in 0..999) { "An MCC and an MNC must be in 0..999." }
    }
}

/**
 * One cell of a site.
 *
 * @property towerId The `towers` row ID.
 * @property radio "gsm", "umts", "lte" or "nr".
 * @property mcc The mobile country code.
 * @property mnc The mobile network code.
 * @property area The LAC or TAC.
 * @property cid The CI, ECI or NCI.
 * @property lat The position from own fixes.
 * @property lon The position from own fixes.
 * @property band The band seen, or null when not known.
 * @property used True when the cell served this phone, false when it was only a neighbour, null
 *   when the cell history was not available.
 * @property firstSeenMs The first time this phone saw the cell, or null.
 * @property lastSeenMs The last time this phone saw the cell, or null.
 * @property trust The trust results of the detectors (JSON object), or null.
 */
data class SiteCell(
    val towerId: Long,
    val radio: String,
    val mcc: Int,
    val mnc: Int,
    val area: Long,
    val cid: Long,
    val lat: Double,
    val lon: Double,
    val band: String?,
    val used: Boolean?,
    val firstSeenMs: Long?,
    val lastSeenMs: Long?,
    val trust: String?,
)

/** How the cells of a site were grouped. */
enum class SiteGrouping {
    /** LTE cells with the same operator and the same eNB ID (ECI >> 8). */
    LTE_ENB,

    /** Cells of one operator whose own position fixes are within 50 m of the first cell. */
    POSITION,
}

/**
 * One cell site: cells that belong to one base station.
 *
 * @property key A stable key: `lte:<mcc>-<mnc>:enb:<id>` or `pos:<mcc>-<mnc>:<first tower ID>`.
 * @property grouping How the cells were grouped.
 * @property mcc The mobile country code.
 * @property mnc The mobile network code.
 * @property enbId The eNB ID for an LTE site, otherwise null.
 * @property lat The centre of the cell positions.
 * @property lon The centre of the cell positions.
 * @property cells The cells, ordered by tower ID.
 * @property radios The radios seen at this site.
 * @property bands The bands seen at this site.
 * @property used True when a cell of the site served this phone, false when every cell is known
 *   to be a neighbour only, null when that is not known for some cells and none served.
 * @property firstSeenMs The first time this phone saw a cell of the site, or null.
 * @property lastSeenMs The last time this phone saw a cell of the site, or null.
 */
data class CellSite(
    val key: String,
    val grouping: SiteGrouping,
    val mcc: Int,
    val mnc: Int,
    val enbId: Long?,
    val lat: Double,
    val lon: Double,
    val cells: List<SiteCell>,
    val radios: Set<String>,
    val bands: Set<String>,
    val used: Boolean?,
    val firstSeenMs: Long?,
    val lastSeenMs: Long?,
)

/**
 * The result of an area query.
 *
 * @property sites The sites, ordered by key.
 * @property skippedTowers Towers in the box that were left out: no position, a radio that is not
 *   known, or past [TowerAreaQuery.MAX_TOWERS].
 * @property truncated True when the box held more than [TowerAreaQuery.MAX_TOWERS] towers.
 * @property historyMissing True when the cell history was not read for some cells (lookup limit or
 *   read error). Their [SiteCell.used] is null.
 */
data class AreaResult(
    val sites: List<CellSite>,
    val skippedTowers: Int,
    val truncated: Boolean,
    val historyMissing: Boolean,
)
