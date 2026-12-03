package dev.nightjar.mast.store.publicdata

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import dev.nightjar.mast.store.api.MapRegionDao
import dev.nightjar.mast.store.api.MapRegionRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [MapRegionDao] for `map_regions`.
 *
 * The abstract members are the SQL. Consumers use the [MapRegionDao] functions only.
 */
@Dao
abstract class RoomMapRegionDao : MapRegionDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertEntity(entity: MapRegionEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertEntityIfAbsent(entity: MapRegionEntity): Long

    @Query("SELECT * FROM map_regions ORDER BY id, build")
    abstract fun observeEntities(): Flow<List<MapRegionEntity>>

    @Query("SELECT * FROM map_regions ORDER BY id, build")
    abstract suspend fun allEntities(): List<MapRegionEntity>

    @Query("SELECT * FROM map_regions WHERE id = :id AND build = :build")
    abstract suspend fun entity(id: String, build: String): MapRegionEntity?

    @Query("SELECT * FROM map_regions WHERE id = :id AND build <> :build")
    abstract suspend fun otherBuildEntities(id: String, build: String): List<MapRegionEntity>

    @Query("SELECT * FROM map_regions WHERE id = :id")
    abstract suspend fun regionEntities(id: String): List<MapRegionEntity>

    @Query("UPDATE map_regions SET done_bytes = :doneBytes, etag = :etag WHERE id = :id AND build = :build")
    abstract suspend fun updateProgressEntity(id: String, build: String, doneBytes: Long, etag: String?): Int

    @Query("UPDATE map_regions SET state = :state WHERE id = :id AND build = :build")
    abstract suspend fun updateStateEntity(id: String, build: String, state: String): Int

    @Query("UPDATE map_regions SET last_used_ms = :atMs WHERE id = :id AND state = 'complete'")
    abstract suspend fun updateLastUsed(id: String, atMs: Long): Int

    @Query("UPDATE map_regions SET state = 'complete', done_bytes = bytes, etag = NULL, last_used_ms = :atMs WHERE id = :id AND build = :build")
    abstract suspend fun completeEntity(id: String, build: String, atMs: Long): Int

    @Query("DELETE FROM map_regions WHERE id = :id AND build <> :build")
    abstract suspend fun deleteOtherBuilds(id: String, build: String): Int

    @Query("DELETE FROM map_regions WHERE id = :id AND build = :build")
    abstract suspend fun deleteBuildEntity(id: String, build: String): Int

    @Query("DELETE FROM map_regions WHERE id = :id")
    abstract suspend fun deleteRegionEntities(id: String): Int

    override fun observeAll(): Flow<List<MapRegionRow>> = observeEntities().map { list -> list.map { it.toRow() } }

    override suspend fun all(): List<MapRegionRow> = allEntities().map { it.toRow() }

    override suspend fun get(id: String, build: String): MapRegionRow? = entity(id, build)?.toRow()

    override suspend fun upsert(row: MapRegionRow) = upsertEntity(row.toEntity())

    override suspend fun insertIfAbsent(row: MapRegionRow): Boolean = insertEntityIfAbsent(row.toEntity()) != -1L

    override suspend fun updateProgress(id: String, build: String, doneBytes: Long, etag: String?): Boolean =
        updateProgressEntity(id, build, doneBytes, etag) > 0

    override suspend fun setState(id: String, build: String, state: String): Boolean =
        updateStateEntity(id, build, state) > 0

    override suspend fun markUsed(id: String, atMs: Long) {
        updateLastUsed(id, atMs)
    }

    @Transaction
    override suspend fun promote(id: String, build: String, atMs: Long): List<MapRegionRow>? {
        if (entity(id, build) == null) return null
        val older = otherBuildEntities(id, build).map { it.toRow() }
        completeEntity(id, build, atMs)
        deleteOtherBuilds(id, build)
        return older
    }

    override suspend fun deleteBuild(id: String, build: String): Boolean = deleteBuildEntity(id, build) > 0

    @Transaction
    override suspend fun delete(id: String): List<MapRegionRow> {
        val rows = regionEntities(id).map { it.toRow() }
        deleteRegionEntities(id)
        return rows
    }
}
