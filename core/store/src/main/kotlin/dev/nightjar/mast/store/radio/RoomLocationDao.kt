package dev.nightjar.mast.store.radio

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.LocationFixRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Room implementation of [LocationDao]. Ranges are half open: a row is in `[fromMs, toMs)`. */
@Dao
abstract class RoomLocationDao : LocationDao {

    @Insert
    abstract suspend fun insertFixEntities(entities: List<LocationFixEntity>): List<Long>

    @Query("SELECT * FROM location_fixes WHERE ts_ms >= :fromMs AND ts_ms < :toMs ORDER BY ts_ms, id")
    abstract suspend fun fixEntities(fromMs: Long, toMs: Long): List<LocationFixEntity>

    @Query("SELECT * FROM location_fixes ORDER BY ts_ms DESC, id DESC LIMIT 1")
    abstract suspend fun latestFixEntity(): LocationFixEntity?

    @Query("SELECT * FROM location_fixes ORDER BY ts_ms DESC, id DESC LIMIT 1")
    abstract fun observeLatestFixEntity(): Flow<LocationFixEntity?>

    override suspend fun insertFixes(rows: List<LocationFixRow>): List<Long> =
        insertFixEntities(rows.map { it.toEntity() })

    override suspend fun fixes(fromMs: Long, toMs: Long): List<LocationFixRow> =
        fixEntities(fromMs, toMs).map { it.toRow() }

    override suspend fun latestFix(): LocationFixRow? = latestFixEntity()?.toRow()

    override fun observeLatestFix(): Flow<LocationFixRow?> =
        observeLatestFixEntity().map { it?.toRow() }.distinctUntilChanged()
}
