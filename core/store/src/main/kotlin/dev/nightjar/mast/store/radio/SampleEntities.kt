package dev.nightjar.mast.store.radio

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.CellSampleRollupRow
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.NeighbourReportRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.SibNeighbourListRow
import dev.nightjar.mast.store.events.SimEntity

/** The `cell_samples` table: the serving cell, sampled every 1 s (screen on) or every 5 s. */
@Entity(
    tableName = "cell_samples",
    foreignKeys = [
        ForeignKey(entity = SimEntity::class, parentColumns = ["id"], childColumns = ["sim_id"]),
    ],
    indices = [Index(name = "idx_cell_samples_sim_ts", value = ["sim_id", "ts_ms"])],
)
data class CellSampleEntity(
    /** 0 on insert: SQLite then assigns the row id. */
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "ts_ms") val tsMs: Long,
    @ColumnInfo(name = "sim_id") val simId: Long,
    @ColumnInfo(name = "net_type") val netType: String,
    @ColumnInfo(name = "band") val band: String?,
    @ColumnInfo(name = "arfcn") val arfcn: Int?,
    @ColumnInfo(name = "pci") val pci: Int?,
    @ColumnInfo(name = "cell_key") val cellKey: String?,
    @ColumnInfo(name = "tac") val tac: Long?,
    /** NR: SS-RSRP. */
    @ColumnInfo(name = "rsrp") val rsrp: Double?,
    /** NR: SS-RSRQ. */
    @ColumnInfo(name = "rsrq") val rsrq: Double?,
    /** NR: SS-SINR. */
    @ColumnInfo(name = "sinr") val sinr: Double?,
    @ColumnInfo(name = "ta") val ta: Int?,
    /** "none", "nsa" or "sa". */
    @ColumnInfo(name = "nr_state") val nrState: String?,
    @ColumnInfo(name = "screen_on") val screenOn: Boolean,
)

/** The `cell_sample_rollups` table: one SIM, one minute. */
@Entity(
    tableName = "cell_sample_rollups",
    primaryKeys = ["sim_id", "minute_ms"],
    foreignKeys = [
        ForeignKey(entity = SimEntity::class, parentColumns = ["id"], childColumns = ["sim_id"]),
    ],
)
data class CellSampleRollupEntity(
    @ColumnInfo(name = "sim_id") val simId: Long,
    @ColumnInfo(name = "minute_ms") val minuteMs: Long,
    /** Dominant cell in the minute. */
    @ColumnInfo(name = "cell_key") val cellKey: String?,
    /** Dominant network type in the minute. */
    @ColumnInfo(name = "net_type") val netType: String?,
    /** JSON object of seconds per network type, for example {"lte":42,"nr":18}. */
    @ColumnInfo(name = "net_type_seconds") val netTypeSeconds: String,
    @ColumnInfo(name = "rsrp_min") val rsrpMin: Double?,
    @ColumnInfo(name = "rsrp_mean") val rsrpMean: Double?,
    @ColumnInfo(name = "rsrp_max") val rsrpMax: Double?,
    @ColumnInfo(name = "rsrq_min") val rsrqMin: Double?,
    @ColumnInfo(name = "rsrq_mean") val rsrqMean: Double?,
    @ColumnInfo(name = "rsrq_max") val rsrqMax: Double?,
    @ColumnInfo(name = "sinr_min") val sinrMin: Double?,
    @ColumnInfo(name = "sinr_mean") val sinrMean: Double?,
    @ColumnInfo(name = "sinr_max") val sinrMax: Double?,
    @ColumnInfo(name = "ta_min") val taMin: Int?,
    @ColumnInfo(name = "ta_max") val taMax: Int?,
    @ColumnInfo(name = "sample_count") val sampleCount: Int,
)

/** The `neighbour_reports` table: the neighbours the phone measured. */
@Entity(
    tableName = "neighbour_reports",
    foreignKeys = [
        ForeignKey(entity = SimEntity::class, parentColumns = ["id"], childColumns = ["sim_id"]),
    ],
    indices = [Index(name = "idx_neighbour_reports_sim_ts", value = ["sim_id", "ts_ms"])],
)
class NeighbourReportEntity(
    /** 0 on insert: SQLite then assigns the row id. */
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "ts_ms") val tsMs: Long,
    @ColumnInfo(name = "sim_id") val simId: Long,
    @ColumnInfo(name = "serving_cell_key") val servingCellKey: String?,
    /** Packed list of network type, ARFCN, PCI, RSRP, RSRQ and optional cell key. */
    @ColumnInfo(name = "neighbours") val neighbours: ByteArray,
)

/** The `sib_neighbour_lists` table: the neighbours a serving cell advertises. */
@Entity(
    tableName = "sib_neighbour_lists",
    foreignKeys = [
        ForeignKey(entity = SimEntity::class, parentColumns = ["id"], childColumns = ["sim_id"]),
    ],
    indices = [Index(name = "idx_sib_lists_cell", value = ["serving_cell_key", "ts_ms"])],
)
class SibNeighbourListEntity(
    /** 0 on insert: SQLite then assigns the row id. */
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "ts_ms") val tsMs: Long,
    @ColumnInfo(name = "sim_id") val simId: Long,
    @ColumnInfo(name = "serving_cell_key") val servingCellKey: String,
    /** Packed list of network type, ARFCN and optional PCI. Empty means "no neighbours advertised". */
    @ColumnInfo(name = "advertised") val advertised: ByteArray,
)

/** The `net_type_spans` table: data for the network-type strip. */
@Entity(
    tableName = "net_type_spans",
    foreignKeys = [
        ForeignKey(entity = SimEntity::class, parentColumns = ["id"], childColumns = ["sim_id"]),
    ],
    indices = [Index(name = "idx_net_type_spans_sim_start", value = ["sim_id", "start_ms"])],
)
data class NetTypeSpanEntity(
    /** 0 on insert: SQLite then assigns the row id. */
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "sim_id") val simId: Long,
    @ColumnInfo(name = "start_ms") val startMs: Long,
    /** Null while the span is open. */
    @ColumnInfo(name = "end_ms") val endMs: Long?,
    /** "nr", "lte", "umts", "gsm" or "none". */
    @ColumnInfo(name = "net_type") val netType: String,
    @ColumnInfo(name = "nr_state") val nrState: String?,
    /** "on", "off" or "unknown". */
    @ColumnInfo(name = "cipher") val cipher: String?,
    @ColumnInfo(name = "cell_key") val cellKey: String?,
)

internal fun CellSampleRow.toEntity() = CellSampleEntity(
    id = id,
    tsMs = tsMs,
    simId = simId,
    netType = netType,
    band = band,
    arfcn = arfcn,
    pci = pci,
    cellKey = cellKey,
    tac = tac,
    rsrp = rsrp,
    rsrq = rsrq,
    sinr = sinr,
    ta = ta,
    nrState = nrState,
    screenOn = screenOn,
)

internal fun CellSampleEntity.toRow() = CellSampleRow(
    id = id,
    tsMs = tsMs,
    simId = simId,
    netType = netType,
    band = band,
    arfcn = arfcn,
    pci = pci,
    cellKey = cellKey,
    tac = tac,
    rsrp = rsrp,
    rsrq = rsrq,
    sinr = sinr,
    ta = ta,
    nrState = nrState,
    screenOn = screenOn,
)

internal fun CellSampleRollupRow.toEntity() = CellSampleRollupEntity(
    simId = simId,
    minuteMs = minuteMs,
    cellKey = cellKey,
    netType = netType,
    netTypeSeconds = netTypeSeconds,
    rsrpMin = rsrpMin,
    rsrpMean = rsrpMean,
    rsrpMax = rsrpMax,
    rsrqMin = rsrqMin,
    rsrqMean = rsrqMean,
    rsrqMax = rsrqMax,
    sinrMin = sinrMin,
    sinrMean = sinrMean,
    sinrMax = sinrMax,
    taMin = taMin,
    taMax = taMax,
    sampleCount = sampleCount,
)

internal fun CellSampleRollupEntity.toRow() = CellSampleRollupRow(
    simId = simId,
    minuteMs = minuteMs,
    cellKey = cellKey,
    netType = netType,
    netTypeSeconds = netTypeSeconds,
    rsrpMin = rsrpMin,
    rsrpMean = rsrpMean,
    rsrpMax = rsrpMax,
    rsrqMin = rsrqMin,
    rsrqMean = rsrqMean,
    rsrqMax = rsrqMax,
    sinrMin = sinrMin,
    sinrMean = sinrMean,
    sinrMax = sinrMax,
    taMin = taMin,
    taMax = taMax,
    sampleCount = sampleCount,
)

internal fun NeighbourReportRow.toEntity() = NeighbourReportEntity(
    id = id,
    tsMs = tsMs,
    simId = simId,
    servingCellKey = servingCellKey,
    neighbours = neighbours.toByteArray(),
)

internal fun NeighbourReportEntity.toRow() = NeighbourReportRow(
    id = id,
    tsMs = tsMs,
    simId = simId,
    servingCellKey = servingCellKey,
    neighbours = Blob.of(neighbours),
)

internal fun SibNeighbourListRow.toEntity() = SibNeighbourListEntity(
    id = id,
    tsMs = tsMs,
    simId = simId,
    servingCellKey = servingCellKey,
    advertised = advertised.toByteArray(),
)

internal fun SibNeighbourListEntity.toRow() = SibNeighbourListRow(
    id = id,
    tsMs = tsMs,
    simId = simId,
    servingCellKey = servingCellKey,
    advertised = Blob.of(advertised),
)

internal fun NetTypeSpanRow.toEntity() = NetTypeSpanEntity(
    id = id,
    simId = simId,
    startMs = startMs,
    endMs = endMs,
    netType = netType,
    nrState = nrState,
    cipher = cipher,
    cellKey = cellKey,
)

internal fun NetTypeSpanEntity.toRow() = NetTypeSpanRow(
    id = id,
    simId = simId,
    startMs = startMs,
    endMs = endMs,
    netType = netType,
    nrState = nrState,
    cipher = cipher,
    cellKey = cellKey,
)
