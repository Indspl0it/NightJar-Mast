package dev.nightjar.mast.store.control

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import dev.nightjar.mast.store.api.BaselineHeldDao
import dev.nightjar.mast.store.api.BaselineHeldRow

/**
 * Room implementation of [BaselineHeldDao] for `baseline_held`.
 *
 * The abstract members are the SQL. Consumers use the [BaselineHeldDao] functions only. No table
 * references `baseline_held`, so REPLACE is a safe upsert on the primary key.
 */
@Dao
abstract class RoomBaselineHeldDao : BaselineHeldDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putEntities(entities: List<BaselineHeldEntity>)

    // The ID list is cut into chunks by the caller, so it stays below the SQLite variable limit.
    @Query("DELETE FROM baseline_held WHERE id IN (:ids)")
    abstract suspend fun deleteByIds(ids: List<Long>): Int

    @Query("SELECT * FROM baseline_held ORDER BY id")
    abstract suspend fun allEntities(): List<BaselineHeldEntity>

    @Transaction
    override suspend fun apply(deleteIds: Collection<Long>, upserts: Collection<BaselineHeldRow>) {
        for (chunk in deleteIds.chunked(ID_CHUNK)) deleteByIds(chunk)
        for (chunk in upserts.chunked(ROW_CHUNK)) putEntities(chunk.map { it.toEntity() })
    }

    override suspend fun all(): List<BaselineHeldRow> = allEntities().map { it.toRow() }

    private companion object {
        // Below the lowest SQLite variable limit (999). A row has 11 columns.
        const val ID_CHUNK = 500
        const val ROW_CHUNK = 80
    }
}
