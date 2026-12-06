package dev.nightjar.mast.store.radio

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.towers.CellDayEntity
import dev.nightjar.mast.store.towers.CellDays
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** The number of calendar days of one cell, as the grouped read of `cell_days` returns it. */
data class CellDayCount(
    @ColumnInfo(name = "cell_key") val cellKey: String,
    @ColumnInfo(name = "days") val days: Int,
)

/**
 * Room implementation of [CellDao] on the `cells` and `cell_sightings` tables.
 *
 * Ranges are half open: a row is in `[fromMs, toMs)`.
 */
@Dao
abstract class RoomCellDao : CellDao {

    @Upsert
    abstract suspend fun upsertCellEntity(entity: CellEntity)

    @Query("SELECT * FROM cells WHERE cell_key = :cellKey")
    abstract suspend fun cellEntity(cellKey: String): CellEntity?

    @Query("SELECT * FROM cells WHERE cell_key IN (:cellKeys)")
    abstract suspend fun cellEntitiesByKeys(cellKeys: List<String>): List<CellEntity>

    @Query("SELECT * FROM cells WHERE cell_key = :cellKey")
    abstract fun observeCellEntity(cellKey: String): Flow<CellEntity?>

    @Query("SELECT * FROM cells WHERE last_seen_ms >= :sinceMs ORDER BY last_seen_ms DESC, cell_key")
    abstract suspend fun cellEntitiesSeenSince(sinceMs: Long): List<CellEntity>

    @Query("SELECT * FROM cells ORDER BY last_seen_ms DESC, cell_key LIMIT :limit")
    abstract suspend fun recentCellEntities(limit: Int): List<CellEntity>

    @Query("SELECT * FROM cells WHERE pci = :pci AND arfcn = :arfcn ORDER BY cell_key")
    abstract suspend fun cellEntitiesByPciArfcn(pci: Int, arfcn: Int): List<CellEntity>

    @Query("SELECT * FROM cells WHERE mcc = :mcc AND mnc = :mnc AND tac_lac = :tacLac ORDER BY cell_key")
    abstract suspend fun cellEntitiesByArea(mcc: Int, mnc: Int, tacLac: Long): List<CellEntity>

    @Insert
    abstract suspend fun insertSightingEntities(entities: List<CellSightingEntity>): List<Long>

    /** Adds the days that are new. A day that is already there keeps its row and its time. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertDayEntities(entities: List<CellDayEntity>)

    @Query("SELECT COUNT(*) FROM cell_days WHERE cell_key = :cellKey")
    abstract suspend fun dayCount(cellKey: String): Int

    /** The number of days of each listed cell that has any: one grouped statement for the whole list. */
    @Query("SELECT cell_key AS cell_key, COUNT(*) AS days FROM cell_days WHERE cell_key IN (:cellKeys) GROUP BY cell_key")
    abstract suspend fun dayCounts(cellKeys: List<String>): List<CellDayCount>

    @Query(
        "SELECT * FROM cell_sightings WHERE cell_key = :cellKey AND ts_ms >= :fromMs AND ts_ms < :toMs " +
            "ORDER BY ts_ms, id",
    )
    abstract suspend fun sightingEntities(cellKey: String, fromMs: Long, toMs: Long): List<CellSightingEntity>

    override suspend fun upsertCell(row: CellRow) = upsertCellEntity(row.toEntity())

    override suspend fun cell(cellKey: String): CellRow? = cellEntity(cellKey)?.toRow()

    override suspend fun cellsByKeys(cellKeys: Collection<String>): Map<String, CellRow> {
        val out = LinkedHashMap<String, CellRow>()
        // SQLite limits the number of bound parameters, so many keys go in chunks.
        for (chunk in cellKeys.distinct().chunked(MAX_KEYS_PER_STATEMENT)) {
            for (entity in cellEntitiesByKeys(chunk)) out[entity.cellKey] = entity.toRow()
        }
        return out
    }

    override fun observeCell(cellKey: String): Flow<CellRow?> =
        observeCellEntity(cellKey).map { it?.toRow() }.distinctUntilChanged()

    override suspend fun cellsSeenSince(sinceMs: Long): List<CellRow> =
        cellEntitiesSeenSince(sinceMs).map { it.toRow() }

    override suspend fun cellsByPciArfcn(pci: Int, arfcn: Int): List<CellRow> =
        cellEntitiesByPciArfcn(pci, arfcn).map { it.toRow() }

    override suspend fun cellsByArea(mcc: Int, mnc: Int, tacLac: Long): List<CellRow> =
        cellEntitiesByArea(mcc, mnc, tacLac).map { it.toRow() }

    /**
     * Inserts the sightings and, in the same transaction, the calendar day of each sighting (see
     * [CellDays]). The days make the known-towers count: it needs no position fix and it stays after
     * the sightings age out.
     */
    @Transaction
    override suspend fun insertSightings(rows: List<CellSightingRow>): List<Long> {
        val ids = insertSightingEntities(rows.map { it.toEntity() })
        val days = CellDays.daysOf(rows, ZoneId.systemDefault())
        if (days.isNotEmpty()) insertDayEntities(days)
        return ids
    }

    override suspend fun seenDays(cellKey: String): Int = dayCount(cellKey)

    override suspend fun seenDaysOf(cellKeys: Collection<String>): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        // SQLite limits the number of bound parameters, so many keys go in chunks.
        for (chunk in cellKeys.distinct().chunked(MAX_KEYS_PER_STATEMENT)) {
            for (count in dayCounts(chunk)) if (count.days > 0) out[count.cellKey] = count.days
        }
        return out
    }

    override suspend fun sightings(cellKey: String, fromMs: Long, toMs: Long): List<CellSightingRow> =
        sightingEntities(cellKey, fromMs, toMs).map { it.toRow() }

    /** The [limit] most recently seen cells, most recent first. Used by the cell history read model. */
    suspend fun recentCells(limit: Int): List<CellRow> = recentCellEntities(limit).map { it.toRow() }

    private companion object {
        /** Below the SQLite default limit of 999 bound parameters. */
        const val MAX_KEYS_PER_STATEMENT = 900
    }
}
