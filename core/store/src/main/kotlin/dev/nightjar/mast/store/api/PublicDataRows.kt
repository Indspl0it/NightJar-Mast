package dev.nightjar.mast.store.api

// Rows of the public-data tables. External tower data is withdrawn: only towers rows with source
// "own" are written, and tower_packs stays empty. The columns stay because the schema is frozen.

/** One `tower_packs` row. Withdrawn: never written. */
data class TowerPackRow(
    val id: Long = 0,
    val source: String,
    val mcc: Int,
    /** Source export date. */
    val version: String,
    val rowCount: Int,
    val sha256: String,
    /** Null means the whole MCC. Otherwise a JSON list of tile box ids. */
    val regionFilter: String? = null,
    /** "importing", "active" or "superseded". */
    val state: String,
    val importedMs: Long,
)

/** One `towers` row. The key is (radio, mcc, mnc, area, cid, source). */
data class TowerRow(
    val id: Long = 0,
    /** Null for source "own". */
    val packId: Long? = null,
    /** Always [SOURCE_OWN] for rows written now. */
    val source: String = SOURCE_OWN,
    /** "gsm", "umts", "lte" or "nr". */
    val radio: String,
    val mcc: Int,
    val mnc: Int,
    /** LAC or TAC. */
    val area: Long,
    val cid: Long,
    val lat: Double? = null,
    val lon: Double? = null,
    val rangeM: Int? = null,
    val samples: Int? = null,
    val srcCreatedMs: Long? = null,
    val srcUpdatedMs: Long? = null,
    /** Own history. */
    val firstSeenMs: Long? = null,
    val lastSeenMs: Long? = null,
    /** JSON object of trust stages, written by detectors. */
    val trust: String? = null,
) {
    companion object {
        /** The only source written now: the phone's own history. */
        const val SOURCE_OWN: String = "own"
    }
}

/** One `data_packs` row: an installed downloaded artifact. */
data class DataPackRow(
    val id: Long = 0,
    /** "tiles_box" or "city_pack". */
    val kind: String,
    /** For example "tiles:box:12". */
    val packKey: String,
    /** Monotonic. Downgrades are refused. */
    val version: Int,
    val sha256: String,
    val sizeBytes: Long,
    /** Withdrawn column. Always null. */
    val signerKey: String? = null,
    val path: String,
    /** "active", "previous" or "rejected". */
    val state: String,
    val rejectReason: String? = null,
    val installedMs: Long,
)

/** One `tile_boxes` row: a grid-snapped map area. */
data class TileBoxRow(
    val id: Long = 0,
    val west: Double,
    val south: Double,
    val east: Double,
    val north: Double,
    val zmin: Int,
    val zmax: Int,
    /** "wide" or "city". */
    val kind: String,
    val cityKey: String? = null,
    val tileCount: Int,
    val doneCount: Int = 0,
    val bytes: Long = 0,
    /** "planned", "fetching", "complete" or "failed". */
    val state: String,
    val createdMs: Long,
    val lastUsedMs: Long? = null,
)

/** One `downloads` row: one request in the download audit log. Never user data. */
data class DownloadRow(
    val id: Long = 0,
    val tsMs: Long,
    val jobId: String,
    /** "tiles". */
    val purpose: String,
    val host: String,
    /** Secret query values are replaced by "•••". */
    val path: String,
    /** Always "GET". */
    val method: String = "GET",
    val bytesIn: Long,
    /** Request body bytes. Always 0. */
    val bytesOut: Long = 0,
    /** HTTP status. Null when blocked or failed before a response. */
    val status: Int? = null,
    val durationMs: Long? = null,
    /** "W,S,E,N" grid box. */
    val regionBox: String? = null,
    /** Null means the request was sent. */
    val blockedReason: String? = null,
)
