package dev.nightjar.mast.store.publicdata

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

// Room entities of the public-data tables.
//
// Columns follow the schema column for column, in the same order. Index names match the schema.
// External tower data is withdrawn: only towers rows with source "own" are written and tower_packs
// stays empty. The columns stay because the schema is frozen.

/** A downloaded tower pack. Withdrawn: never written. */
@Entity(
    tableName = "tower_packs",
    indices = [Index(value = ["mcc", "state"], name = "idx_tower_packs_mcc")],
)
data class TowerPackEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "source")
    val source: String,
    @ColumnInfo(name = "mcc")
    val mcc: Int,
    /** Source export date. */
    @ColumnInfo(name = "version")
    val version: String,
    @ColumnInfo(name = "row_count")
    val rowCount: Int,
    @ColumnInfo(name = "sha256")
    val sha256: String,
    /** Null means the whole MCC. Otherwise a JSON list of tile box ids. */
    @ColumnInfo(name = "region_filter")
    val regionFilter: String?,
    /** "importing", "active" or "superseded". */
    @ColumnInfo(name = "state")
    val state: String,
    @ColumnInfo(name = "imported_ms")
    val importedMs: Long,
)

/** A tower. Only rows with source "own" (the phone's own history) are written. */
@Entity(
    tableName = "towers",
    foreignKeys = [
        ForeignKey(
            entity = TowerPackEntity::class,
            parentColumns = ["id"],
            childColumns = ["pack_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(
            value = ["radio", "mcc", "mnc", "area", "cid", "source"],
            name = "idx_towers_key",
            unique = true,
        ),
        Index(value = ["pack_id"], name = "idx_towers_pack"),
        Index(value = ["lat", "lon"], name = "idx_towers_geo"),
    ],
)
data class TowerEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    /** Null for source "own". */
    @ColumnInfo(name = "pack_id")
    val packId: Long?,
    @ColumnInfo(name = "source")
    val source: String,
    /** "gsm", "umts", "lte" or "nr". */
    @ColumnInfo(name = "radio")
    val radio: String,
    @ColumnInfo(name = "mcc")
    val mcc: Int,
    @ColumnInfo(name = "mnc")
    val mnc: Int,
    /** LAC or TAC. */
    @ColumnInfo(name = "area")
    val area: Long,
    @ColumnInfo(name = "cid")
    val cid: Long,
    @ColumnInfo(name = "lat")
    val lat: Double?,
    @ColumnInfo(name = "lon")
    val lon: Double?,
    @ColumnInfo(name = "range_m")
    val rangeM: Int?,
    @ColumnInfo(name = "samples")
    val samples: Int?,
    @ColumnInfo(name = "src_created_ms")
    val srcCreatedMs: Long?,
    @ColumnInfo(name = "src_updated_ms")
    val srcUpdatedMs: Long?,
    /** Own history. */
    @ColumnInfo(name = "first_seen_ms")
    val firstSeenMs: Long?,
    @ColumnInfo(name = "last_seen_ms")
    val lastSeenMs: Long?,
    /** JSON object of trust stages, written by detectors. */
    @ColumnInfo(name = "trust")
    val trust: String?,
)

/** An installed downloaded artifact. */
@Entity(
    tableName = "data_packs",
    indices = [
        Index(value = ["pack_key", "version"], name = "idx_data_packs_key_version", unique = true),
    ],
)
data class DataPackEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    /** "tiles_box" or "city_pack". */
    @ColumnInfo(name = "kind")
    val kind: String,
    /** For example "tiles:box:12". */
    @ColumnInfo(name = "pack_key")
    val packKey: String,
    /** Monotonic. Downgrades are refused. */
    @ColumnInfo(name = "version")
    val version: Int,
    @ColumnInfo(name = "sha256")
    val sha256: String,
    @ColumnInfo(name = "size_bytes")
    val sizeBytes: Long,
    /** Withdrawn column. Always null. */
    @ColumnInfo(name = "signer_key")
    val signerKey: String?,
    @ColumnInfo(name = "path")
    val path: String,
    /** "active", "previous" or "rejected". */
    @ColumnInfo(name = "state")
    val state: String,
    @ColumnInfo(name = "reject_reason")
    val rejectReason: String?,
    @ColumnInfo(name = "installed_ms")
    val installedMs: Long,
)

/** A grid-snapped map area. */
@Entity(tableName = "tile_boxes")
data class TileBoxEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "west")
    val west: Double,
    @ColumnInfo(name = "south")
    val south: Double,
    @ColumnInfo(name = "east")
    val east: Double,
    @ColumnInfo(name = "north")
    val north: Double,
    @ColumnInfo(name = "zmin")
    val zmin: Int,
    @ColumnInfo(name = "zmax")
    val zmax: Int,
    /** "wide" or "city". */
    @ColumnInfo(name = "kind")
    val kind: String,
    @ColumnInfo(name = "city_key")
    val cityKey: String?,
    @ColumnInfo(name = "tile_count")
    val tileCount: Int,
    @ColumnInfo(name = "done_count", defaultValue = "0")
    val doneCount: Int,
    @ColumnInfo(name = "bytes", defaultValue = "0")
    val bytes: Long,
    /** "planned", "fetching", "complete" or "failed". */
    @ColumnInfo(name = "state")
    val state: String,
    @ColumnInfo(name = "created_ms")
    val createdMs: Long,
    @ColumnInfo(name = "last_used_ms")
    val lastUsedMs: Long?,
)

/**
 * One map region file (one build of one region). The key is the region id with the build, so a new
 * build downloads next to the old one, and the old row goes only when the new file is complete.
 */
@Entity(tableName = "map_regions", primaryKeys = ["id", "build"])
data class MapRegionEntity(
    /** The region id of the manifest: lower-case letters, digits and hyphens. */
    @ColumnInfo(name = "id")
    val id: String,
    /** The build of the file: digits. */
    @ColumnInfo(name = "build")
    val build: String,
    @ColumnInfo(name = "name")
    val name: String,
    /** Two-letter country code of the manifest. */
    @ColumnInfo(name = "country")
    val country: String,
    @ColumnInfo(name = "west")
    val west: Double,
    @ColumnInfo(name = "south")
    val south: Double,
    @ColumnInfo(name = "east")
    val east: Double,
    @ColumnInfo(name = "north")
    val north: Double,
    /** The size of the whole file, from the signed manifest. */
    @ColumnInfo(name = "bytes")
    val bytes: Long,
    /** The bytes of the partial file that are on the phone. */
    @ColumnInfo(name = "done_bytes")
    val doneBytes: Long,
    @ColumnInfo(name = "sha256")
    val sha256: String,
    /** The validator of the partial file for a resume, or null. */
    @ColumnInfo(name = "etag")
    val etag: String?,
    /** "pending", "complete" or "corrupt". */
    @ColumnInfo(name = "state")
    val state: String,
    /** True when the user chose the region: the size cap never removes it. */
    @ColumnInfo(name = "pinned")
    val pinned: Boolean,
    @ColumnInfo(name = "created_ms")
    val createdMs: Long,
    @ColumnInfo(name = "last_used_ms")
    val lastUsedMs: Long?,
    /** A plain file name in the folder of the region. */
    @ColumnInfo(name = "file_name")
    val fileName: String,
)

/** One request in the download audit log. Never user data. */
@Entity(
    tableName = "downloads",
    indices = [Index(value = ["ts_ms"], name = "idx_downloads_ts")],
)
data class DownloadEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "ts_ms")
    val tsMs: Long,
    @ColumnInfo(name = "job_id")
    val jobId: String,
    /** "tiles". */
    @ColumnInfo(name = "purpose")
    val purpose: String,
    @ColumnInfo(name = "host")
    val host: String,
    /** Secret query values are replaced by a bullet mask. */
    @ColumnInfo(name = "path")
    val path: String,
    /** Always "GET". */
    @ColumnInfo(name = "method")
    val method: String,
    @ColumnInfo(name = "bytes_in")
    val bytesIn: Long,
    /** Request body bytes. Always 0. */
    @ColumnInfo(name = "bytes_out")
    val bytesOut: Long,
    /** HTTP status. Null when blocked or failed before a response. */
    @ColumnInfo(name = "status")
    val status: Int?,
    @ColumnInfo(name = "duration_ms")
    val durationMs: Long?,
    /** "W,S,E,N" grid box. */
    @ColumnInfo(name = "region_box")
    val regionBox: String?,
    /** Null means the request was sent. */
    @ColumnInfo(name = "blocked_reason")
    val blockedReason: String?,
)
