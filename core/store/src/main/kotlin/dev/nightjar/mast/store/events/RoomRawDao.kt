package dev.nightjar.mast.store.events

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import dev.nightjar.mast.store.api.RawDao
import dev.nightjar.mast.store.api.RawFrameRow
import dev.nightjar.mast.store.api.RawSliceRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [RawDao] for `raw_frames` and `raw_slices`.
 *
 * The abstract members are the SQL. Consumers use the [RawDao] functions only.
 */
@Dao
abstract class RoomRawDao : RawDao {

    // ----- raw_frames -----

    /** Returns -1 at the position of each row whose (boot_id, raw_ref) exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertFrameEntities(entities: List<RawFrameEntity>): List<Long>

    @Query("SELECT * FROM raw_frames WHERE boot_id = :bootId AND raw_ref IN (:rawRefs)")
    abstract suspend fun frameEntitiesByRefs(bootId: String, rawRefs: List<Long>): List<RawFrameEntity>

    @Query("SELECT * FROM raw_frames WHERE ts_ms >= :fromMs AND ts_ms < :toMs ORDER BY ts_ms, id")
    abstract suspend fun frameEntitiesBetween(fromMs: Long, toMs: Long): List<RawFrameEntity>

    override suspend fun insertFrames(rows: List<RawFrameRow>): List<Long> =
        if (rows.isEmpty()) emptyList() else insertFrameEntities(rows.map { it.toEntity() })

    @Transaction
    override suspend fun framesByRefs(bootId: String, rawRefs: Collection<Long>): List<RawFrameRow> =
        rawRefs.distinct()
            .chunked(MAX_IN_LIST)
            .flatMap { chunk -> frameEntitiesByRefs(bootId, chunk) }
            .map { it.toRow() }
            .sortedWith(compareBy({ it.tsMs }, { it.id }))

    override suspend fun framesBetween(fromMs: Long, toMs: Long): List<RawFrameRow> =
        frameEntitiesBetween(fromMs, toMs).map { it.toRow() }

    // ----- raw_slices -----

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertSliceEntity(entity: RawSliceEntity): Long

    @Update
    abstract suspend fun updateSliceEntity(entity: RawSliceEntity): Int

    @Query("DELETE FROM raw_slices WHERE id = :id")
    abstract suspend fun deleteSliceById(id: Long): Int

    @Query("SELECT * FROM raw_slices WHERE id = :id")
    abstract suspend fun sliceEntity(id: Long): RawSliceEntity?

    @Query("SELECT * FROM raw_slices WHERE from_ms < :toMs AND to_ms >= :fromMs ORDER BY from_ms, id")
    abstract suspend fun sliceEntitiesBetween(fromMs: Long, toMs: Long): List<RawSliceEntity>

    @Query("SELECT * FROM raw_slices WHERE incident_id = :incidentId ORDER BY from_ms, id")
    abstract suspend fun sliceEntitiesForIncident(incidentId: Long): List<RawSliceEntity>

    @Query("SELECT COALESCE(SUM(size_bytes), 0) FROM raw_slices WHERE incident_id IS NULL")
    abstract suspend fun sumUnpinnedSliceBytes(): Long

    @Query("SELECT * FROM raw_slices ORDER BY created_ms DESC, id DESC")
    abstract fun observeSliceEntities(): Flow<List<RawSliceEntity>>

    override suspend fun insertSlice(row: RawSliceRow): Long = insertSliceEntity(row.toEntity())

    override suspend fun updateSlice(row: RawSliceRow): Boolean = updateSliceEntity(row.toEntity()) > 0

    override suspend fun deleteSlice(id: Long): Boolean = deleteSliceById(id) > 0

    override suspend fun slice(id: Long): RawSliceRow? = sliceEntity(id)?.toRow()

    override suspend fun slicesBetween(fromMs: Long, toMs: Long): List<RawSliceRow> =
        sliceEntitiesBetween(fromMs, toMs).map { it.toRow() }

    override suspend fun slicesForIncident(incidentId: Long): List<RawSliceRow> =
        sliceEntitiesForIncident(incidentId).map { it.toRow() }

    override suspend fun unpinnedSliceBytes(): Long = sumUnpinnedSliceBytes()

    override fun observeSlices(): Flow<List<RawSliceRow>> =
        observeSliceEntities().map { list -> list.map { it.toRow() } }
}
