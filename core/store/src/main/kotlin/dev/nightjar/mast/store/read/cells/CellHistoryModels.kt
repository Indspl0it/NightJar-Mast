package dev.nightjar.mast.store.read.cells

/** The cell filters of the map screen. */
enum class CellFilter(val routeValue: String) {
    /** All cells. */
    ALL("all"),

    /** Cells that the phone saw for the first time in the query window. */
    NEW("new"),

    /** Cells that are linked to at least one incident. */
    ALERTS("alerts"),
    ;

    companion object {
        /**
         * The filter of a map route value. An unknown value gives [ALL], so a bad value never hides
         * a cell.
         */
        fun fromRoute(value: String?): CellFilter = entries.firstOrNull { it.routeValue == value } ?: ALL
    }
}

/**
 * What the cell history shows.
 *
 * @property filter The cell filter.
 * @property sinceMs Only cells last seen at or after this time, in UTC epoch milliseconds. Null
 *   means all stored cells. [CellFilter.NEW] uses this time as the start of "new". When it is null,
 *   "new" means first seen in the last [CellHistoryRepository.DEFAULT_NEW_WINDOW_MS].
 */
data class CellQuery(val filter: CellFilter = CellFilter.ALL, val sinceMs: Long? = null)

/** A PLMN: the mobile country code and the mobile network code. */
data class Plmn(val mcc: Int, val mnc: Int)

/**
 * The approximate place of a cell: the centre of the phone's own location fixes while the cell
 * served. It is not the real place of the tower.
 *
 * @property accuracyM The accuracy radius in metres, or null when not known.
 */
data class ApproxLocation(val lat: Double, val lon: Double, val accuracyM: Double?)

/**
 * One cell of the cell history. The model is UI-neutral: it holds values, not text.
 *
 * Values that the store holds but that are not valid become null (or 0 for counts). They never
 * cause an error.
 *
 * @property cellKey The canonical cell key. The tower screen takes it.
 * @property netType The radio type: `gsm`, `umts`, `lte` or `nr`.
 * @property plmn The PLMN, or null when not known.
 * @property areaCode The TAC (4G, 5G) or the LAC (2G, 3G), or null when not known.
 * @property cellId The ECI (4G), the NCI (5G) or the CI (2G, 3G), or null when not known.
 * @property pci The physical cell id (4G, 5G) or the scrambling code, or null when not known.
 * @property arfcn The channel number, or null when not known.
 * @property band The band name, or null when not known.
 * @property firstSeenMs The first time the phone saw the cell.
 * @property lastSeenMs The last time the phone saw the cell. Never before [firstSeenMs].
 * @property location The approximate place, or null when the phone has no location for the cell.
 * @property incidentCount The number of incidents linked to the cell.
 */
data class CellHistoryItem(
    val cellKey: String,
    val netType: String,
    val plmn: Plmn?,
    val areaCode: Long?,
    val cellId: Long?,
    val pci: Int?,
    val arfcn: Int?,
    val band: String?,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val location: ApproxLocation?,
    val incidentCount: Int,
)

/**
 * The cell counts for the filter chips.
 *
 * @property truncated True when the store holds more cells than
 *   [CellHistoryRepository.MAX_CELLS]. The counts and the list then leave out the cells seen
 *   longest ago.
 */
data class CellCounts(val all: Int, val new: Int, val alerts: Int, val truncated: Boolean)
