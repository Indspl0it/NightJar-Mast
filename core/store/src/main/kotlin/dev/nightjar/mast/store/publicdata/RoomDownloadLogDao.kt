package dev.nightjar.mast.store.publicdata

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [DownloadLogDao] for `downloads`.
 *
 * The abstract members are the SQL. Consumers use the [DownloadLogDao] functions only.
 */
@Dao
abstract class RoomDownloadLogDao : DownloadLogDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertEntity(entity: DownloadEntity): Long

    @Query("SELECT * FROM downloads WHERE ts_ms >= :fromMs AND ts_ms < :toMs ORDER BY ts_ms, id")
    abstract suspend fun entitiesBetween(fromMs: Long, toMs: Long): List<DownloadEntity>

    @Query("SELECT * FROM downloads ORDER BY ts_ms DESC, id DESC LIMIT :limit")
    abstract fun observeRecentEntities(limit: Int): Flow<List<DownloadEntity>>

    override suspend fun insert(row: DownloadRow): Long = insertEntity(row.toEntity())

    override suspend fun between(fromMs: Long, toMs: Long): List<DownloadRow> =
        entitiesBetween(fromMs, toMs).map { it.toRow() }

    override fun observeRecent(limit: Int): Flow<List<DownloadRow>> =
        observeRecentEntities(limit).map { list -> list.map { it.toRow() } }
}
