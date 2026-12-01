package dev.nightjar.mast.store.control

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import dev.nightjar.mast.store.api.BackupDao
import dev.nightjar.mast.store.api.BackupRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [BackupDao] for `backups`.
 *
 * The abstract members are the SQL. Consumers use the [BackupDao] functions only.
 */
@Dao
abstract class RoomBackupDao : BackupDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertEntity(entity: BackupEntity): Long

    /** Uses idx_backups_partition_ts. */
    @Query("SELECT * FROM backups WHERE `partition` = :partition ORDER BY ts_ms DESC, id DESC LIMIT 1")
    abstract suspend fun latestEntity(partition: String): BackupEntity?

    @Query("SELECT * FROM backups ORDER BY ts_ms DESC, id DESC")
    abstract fun observeEntities(): Flow<List<BackupEntity>>

    @Query("UPDATE backups SET verified_ms = :verifiedMs WHERE id = :id")
    abstract suspend fun setVerified(id: Long, verifiedMs: Long): Int

    @Query("UPDATE backups SET exported_ms = :exportedMs WHERE id = :id")
    abstract suspend fun setExported(id: Long, exportedMs: Long): Int

    override suspend fun insert(row: BackupRow): Long = insertEntity(row.toEntity())

    override suspend fun latest(partition: String): BackupRow? = latestEntity(partition)?.toRow()

    override fun observeAll(): Flow<List<BackupRow>> = observeEntities().map { list -> list.map { it.toRow() } }

    override suspend fun markVerified(id: Long, verifiedMs: Long): Boolean = setVerified(id, verifiedMs) > 0

    override suspend fun markExported(id: Long, exportedMs: Long): Boolean = setExported(id, exportedMs) > 0
}
