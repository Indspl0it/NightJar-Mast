package dev.nightjar.mast.store.radio

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.nightjar.mast.store.api.ModemRateRollupRow
import dev.nightjar.mast.store.api.ModemRateRow
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow

/** The `modem_rates` table: message counts for at most one minute. */
@Entity(tableName = "modem_rates", primaryKeys = ["ts_ms", "msg_class", "sim_id"])
data class ModemRateEntity(
    @ColumnInfo(name = "ts_ms") val tsMs: Long,
    /** The SIM slot, counted from zero. The value -1 means the device (modem-wide). No foreign key. */
    @ColumnInfo(name = "sim_id", defaultValue = "-1") val simId: Long,
    /** Message class, for example "diag_total". */
    @ColumnInfo(name = "msg_class") val msgClass: String,
    @ColumnInfo(name = "count") val count: Int,
    @ColumnInfo(name = "bytes") val bytes: Long,
)

/** The `modem_rate_rollups` table: message counts for one minute. */
@Entity(tableName = "modem_rate_rollups", primaryKeys = ["minute_ms", "msg_class", "sim_id"])
data class ModemRateRollupEntity(
    @ColumnInfo(name = "minute_ms") val minuteMs: Long,
    /** The SIM slot, counted from zero. The value -1 means the device (modem-wide). No foreign key. */
    @ColumnInfo(name = "sim_id", defaultValue = "-1") val simId: Long,
    @ColumnInfo(name = "msg_class") val msgClass: String,
    @ColumnInfo(name = "count") val count: Int,
    @ColumnInfo(name = "bytes") val bytes: Long,
)

/** The `modem_restarts` table: one modem restart. */
@Entity(
    tableName = "modem_restarts",
    indices = [Index(name = "idx_modem_restarts_ts", value = ["ts_ms"])],
)
data class ModemRestartEntity(
    /** 0 on insert: SQLite then assigns the row id. */
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "ts_ms") val tsMs: Long,
    /** Restart reason or crash-dump summary. */
    @ColumnInfo(name = "reason") val reason: String?,
    @ColumnInfo(name = "ssr_count") val ssrCount: Int?,
    @ColumnInfo(name = "cell_key") val cellKey: String?,
    /** Bridge ring crash marker. */
    @ColumnInfo(name = "crash_marker_ref") val crashMarkerRef: Long?,
    /** The event id. No foreign key, because events age out first. */
    @ColumnInfo(name = "event_id") val eventId: Long?,
)

/** The `monitoring_gaps` table: a time when NightJar could not see the modem. */
@Entity(
    tableName = "monitoring_gaps",
    indices = [Index(name = "idx_gaps_start", value = ["start_ms"])],
)
data class MonitoringGapEntity(
    /** 0 on insert: SQLite then assigns the row id. */
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "start_ms") val startMs: Long,
    /** Null while the gap is open. */
    @ColumnInfo(name = "end_ms") val endMs: Long?,
    @ColumnInfo(name = "cause") val cause: String,
    /** The SIM slot, counted from zero. The value -1 means the device. No foreign key: a slot value, not a sims row. */
    @ColumnInfo(name = "sim_id") val simId: Long?,
)

internal fun ModemRateRow.toEntity() =
    ModemRateEntity(tsMs = tsMs, simId = simId, msgClass = msgClass, count = count, bytes = bytes)

internal fun ModemRateEntity.toRow() =
    ModemRateRow(tsMs = tsMs, simId = simId, msgClass = msgClass, count = count, bytes = bytes)

internal fun ModemRateRollupRow.toEntity() =
    ModemRateRollupEntity(minuteMs = minuteMs, simId = simId, msgClass = msgClass, count = count, bytes = bytes)

internal fun ModemRateRollupEntity.toRow() =
    ModemRateRollupRow(minuteMs = minuteMs, simId = simId, msgClass = msgClass, count = count, bytes = bytes)

internal fun ModemRestartRow.toEntity() = ModemRestartEntity(
    id = id,
    tsMs = tsMs,
    reason = reason,
    ssrCount = ssrCount,
    cellKey = cellKey,
    crashMarkerRef = crashMarkerRef,
    eventId = eventId,
)

internal fun ModemRestartEntity.toRow() = ModemRestartRow(
    id = id,
    tsMs = tsMs,
    reason = reason,
    ssrCount = ssrCount,
    cellKey = cellKey,
    crashMarkerRef = crashMarkerRef,
    eventId = eventId,
)

internal fun MonitoringGapRow.toEntity() =
    MonitoringGapEntity(id = id, startMs = startMs, endMs = endMs, cause = cause, simId = simId)

internal fun MonitoringGapEntity.toRow() =
    MonitoringGapRow(id = id, startMs = startMs, endMs = endMs, cause = cause, simId = simId)
