package dev.nightjar.mast.store.radio

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Upsert
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.ModemRateRollupRow
import dev.nightjar.mast.store.api.ModemRateRow
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow

/**
 * Room implementation of [ModemHealthDao].
 *
 * Ranges are half open: a row is in `[fromMs, toMs)`. A gap overlaps the range when it starts
 * before `toMs` and has no end or ends at or after `fromMs`.
 */
@Dao
abstract class RoomModemHealthDao : ModemHealthDao {

    @Upsert
    abstract suspend fun upsertRateEntities(entities: List<ModemRateEntity>)

    @Query(
        "SELECT * FROM modem_rates WHERE ts_ms >= :fromMs AND ts_ms < :toMs " +
            "AND (:msgClass IS NULL OR msg_class = :msgClass) ORDER BY ts_ms, msg_class, sim_id",
    )
    abstract suspend fun rateEntities(fromMs: Long, toMs: Long, msgClass: String?): List<ModemRateEntity>

    @Upsert
    abstract suspend fun upsertRateRollupEntities(entities: List<ModemRateRollupEntity>)

    @Query(
        "SELECT * FROM modem_rate_rollups WHERE minute_ms >= :fromMs AND minute_ms < :toMs " +
            "AND (:msgClass IS NULL OR msg_class = :msgClass) ORDER BY minute_ms, msg_class, sim_id",
    )
    abstract suspend fun rateRollupEntities(fromMs: Long, toMs: Long, msgClass: String?): List<ModemRateRollupEntity>

    @Insert
    abstract suspend fun insertRestartEntity(entity: ModemRestartEntity): Long

    @Query("SELECT * FROM modem_restarts WHERE ts_ms >= :fromMs AND ts_ms < :toMs ORDER BY ts_ms, id")
    abstract suspend fun restartEntities(fromMs: Long, toMs: Long): List<ModemRestartEntity>

    @Insert
    abstract suspend fun insertGapEntity(entity: MonitoringGapEntity): Long

    @Query("UPDATE monitoring_gaps SET end_ms = :endMs WHERE id = :id")
    abstract suspend fun closeGapEntity(id: Long, endMs: Long): Int

    @Query("SELECT * FROM monitoring_gaps WHERE end_ms IS NULL ORDER BY start_ms, id")
    abstract suspend fun openGapEntities(): List<MonitoringGapEntity>

    @Query(
        "SELECT * FROM monitoring_gaps WHERE start_ms < :toMs AND (end_ms IS NULL OR end_ms >= :fromMs) " +
            "ORDER BY start_ms, id",
    )
    abstract suspend fun gapEntities(fromMs: Long, toMs: Long): List<MonitoringGapEntity>

    override suspend fun upsertRates(rows: List<ModemRateRow>) = upsertRateEntities(rows.map { it.toEntity() })

    override suspend fun rates(fromMs: Long, toMs: Long, msgClass: String?): List<ModemRateRow> =
        rateEntities(fromMs, toMs, msgClass).map { it.toRow() }

    override suspend fun upsertRateRollups(rows: List<ModemRateRollupRow>) =
        upsertRateRollupEntities(rows.map { it.toEntity() })

    override suspend fun rateRollups(fromMs: Long, toMs: Long, msgClass: String?): List<ModemRateRollupRow> =
        rateRollupEntities(fromMs, toMs, msgClass).map { it.toRow() }

    override suspend fun insertRestart(row: ModemRestartRow): Long = insertRestartEntity(row.toEntity())

    override suspend fun restarts(fromMs: Long, toMs: Long): List<ModemRestartRow> =
        restartEntities(fromMs, toMs).map { it.toRow() }

    override suspend fun insertGap(row: MonitoringGapRow): Long = insertGapEntity(row.toEntity())

    override suspend fun closeGap(id: Long, endMs: Long): Boolean = closeGapEntity(id, endMs) > 0

    override suspend fun openGaps(): List<MonitoringGapRow> = openGapEntities().map { it.toRow() }

    override suspend fun gaps(fromMs: Long, toMs: Long): List<MonitoringGapRow> =
        gapEntities(fromMs, toMs).map { it.toRow() }
}
