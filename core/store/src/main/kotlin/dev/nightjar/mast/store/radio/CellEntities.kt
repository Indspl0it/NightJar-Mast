package dev.nightjar.mast.store.radio

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.events.SimEntity

/** The `cells` table: one row per cell key, the aggregate of every sighting of that cell. */
@Entity(
    tableName = "cells",
    indices = [
        Index(name = "idx_cells_last_seen", value = ["last_seen_ms"]),
        Index(name = "idx_cells_plmn_tac", value = ["mcc", "mnc", "tac_lac"]),
        Index(name = "idx_cells_pci_arfcn", value = ["pci", "arfcn"]),
    ],
)
data class CellEntity(
    @PrimaryKey @ColumnInfo(name = "cell_key") val cellKey: String,
    @ColumnInfo(name = "net_type") val netType: String,
    @ColumnInfo(name = "mcc") val mcc: Int?,
    @ColumnInfo(name = "mnc") val mnc: Int?,
    @ColumnInfo(name = "tac_lac") val tacLac: Long?,
    /** CI, ECI or NCI. */
    @ColumnInfo(name = "cid") val cid: Long?,
    @ColumnInfo(name = "pci") val pci: Int?,
    @ColumnInfo(name = "arfcn") val arfcn: Int?,
    @ColumnInfo(name = "band") val band: String?,
    @ColumnInfo(name = "first_seen_ms") val firstSeenMs: Long,
    @ColumnInfo(name = "last_seen_ms") val lastSeenMs: Long,
    @ColumnInfo(name = "serving_count", defaultValue = "0") val servingCount: Int,
    @ColumnInfo(name = "neighbour_count", defaultValue = "0") val neighbourCount: Int,
    /** Centroid of own location fixes while the cell was serving. */
    @ColumnInfo(name = "approx_lat") val approxLat: Double?,
    @ColumnInfo(name = "approx_lon") val approxLon: Double?,
    @ColumnInfo(name = "approx_acc_m") val approxAccM: Double?,
    @ColumnInfo(name = "last_rsrp") val lastRsrp: Double?,
    @ColumnInfo(name = "incident_count", defaultValue = "0") val incidentCount: Int,
    /** Withdrawn column (no external tower data). Always null. */
    @ColumnInfo(name = "tower_listed") val towerListed: Boolean?,
)

/** The `cell_sightings` table: one sighting of a cell as serving or neighbour. */
@Entity(
    tableName = "cell_sightings",
    foreignKeys = [
        ForeignKey(entity = SimEntity::class, parentColumns = ["id"], childColumns = ["sim_id"]),
    ],
    indices = [
        Index(name = "idx_cell_sightings_cell_ts", value = ["cell_key", "ts_ms"]),
        Index(name = "idx_cell_sightings_ts", value = ["ts_ms"]),
    ],
)
data class CellSightingEntity(
    /** 0 on insert: SQLite then assigns the row id. */
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "ts_ms") val tsMs: Long,
    @ColumnInfo(name = "sim_id") val simId: Long?,
    @ColumnInfo(name = "cell_key") val cellKey: String,
    /** "serving" or "neighbour". */
    @ColumnInfo(name = "role") val role: String,
    @ColumnInfo(name = "rsrp") val rsrp: Double?,
    @ColumnInfo(name = "lat") val lat: Double?,
    @ColumnInfo(name = "lon") val lon: Double?,
    @ColumnInfo(name = "acc_m") val accM: Double?,
)

internal fun CellRow.toEntity() = CellEntity(
    cellKey = cellKey,
    netType = netType,
    mcc = mcc,
    mnc = mnc,
    tacLac = tacLac,
    cid = cid,
    pci = pci,
    arfcn = arfcn,
    band = band,
    firstSeenMs = firstSeenMs,
    lastSeenMs = lastSeenMs,
    servingCount = servingCount,
    neighbourCount = neighbourCount,
    approxLat = approxLat,
    approxLon = approxLon,
    approxAccM = approxAccM,
    lastRsrp = lastRsrp,
    incidentCount = incidentCount,
    towerListed = towerListed,
)

internal fun CellEntity.toRow() = CellRow(
    cellKey = cellKey,
    netType = netType,
    mcc = mcc,
    mnc = mnc,
    tacLac = tacLac,
    cid = cid,
    pci = pci,
    arfcn = arfcn,
    band = band,
    firstSeenMs = firstSeenMs,
    lastSeenMs = lastSeenMs,
    servingCount = servingCount,
    neighbourCount = neighbourCount,
    approxLat = approxLat,
    approxLon = approxLon,
    approxAccM = approxAccM,
    lastRsrp = lastRsrp,
    incidentCount = incidentCount,
    towerListed = towerListed,
)

internal fun CellSightingRow.toEntity() = CellSightingEntity(
    id = id,
    tsMs = tsMs,
    simId = simId,
    cellKey = cellKey,
    role = role,
    rsrp = rsrp,
    lat = lat,
    lon = lon,
    accM = accM,
)

internal fun CellSightingEntity.toRow() = CellSightingRow(
    id = id,
    tsMs = tsMs,
    simId = simId,
    cellKey = cellKey,
    role = role,
    rsrp = rsrp,
    lat = lat,
    lon = lon,
    accM = accM,
)
