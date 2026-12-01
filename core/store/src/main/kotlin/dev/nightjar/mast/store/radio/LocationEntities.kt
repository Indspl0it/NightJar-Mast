package dev.nightjar.mast.store.radio

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.nightjar.mast.store.api.LocationFixRow

/** The `location_fixes` table: own location fixes. */
@Entity(
    tableName = "location_fixes",
    indices = [Index(name = "idx_location_ts", value = ["ts_ms"])],
)
data class LocationFixEntity(
    /** 0 on insert: SQLite then assigns the row id. */
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "ts_ms") val tsMs: Long,
    @ColumnInfo(name = "lat") val lat: Double,
    @ColumnInfo(name = "lon") val lon: Double,
    @ColumnInfo(name = "acc_m") val accM: Double?,
    @ColumnInfo(name = "speed_mps") val speedMps: Double?,
    /** "gps" or "passive". */
    @ColumnInfo(name = "provider") val provider: String,
    @ColumnInfo(name = "moving") val moving: Boolean,
)

internal fun LocationFixRow.toEntity() = LocationFixEntity(
    id = id,
    tsMs = tsMs,
    lat = lat,
    lon = lon,
    accM = accM,
    speedMps = speedMps,
    provider = provider,
    moving = moving,
)

internal fun LocationFixEntity.toRow() = LocationFixRow(
    id = id,
    tsMs = tsMs,
    lat = lat,
    lon = lon,
    accM = accM,
    speedMps = speedMps,
    provider = provider,
    moving = moving,
)
