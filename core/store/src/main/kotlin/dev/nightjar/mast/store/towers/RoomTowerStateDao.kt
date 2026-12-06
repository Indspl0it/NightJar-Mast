package dev.nightjar.mast.store.towers

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Room reads and writes of `tower_states`. An app mark is written once: an insert that finds the cell
 * key keeps the old row, so an earlier mark, its area and its time never change. Only the row of a
 * user decision is replaced by an app mark ([replaceRowOf]), and a user decision replaces any row
 * ([replace]).
 */
@Dao
abstract class RoomTowerStateDao {
    /** Inserts the row. The result is the row ID, or -1 when a row with this cell key was already there. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertIfAbsent(entity: TowerStateEntity): Long

    /** Inserts the row, or replaces the row that has this cell key. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun replace(entity: TowerStateEntity): Long

    /**
     * Rewrites the row of [cellKey] only when it was set by [oldSetBy]. The result is the number of
     * rows that changed: 1, or 0 when the row has another setter or does not exist. One statement, so
     * two writers cannot both win.
     */
    @Query(
        "UPDATE tower_states SET state = :state, set_by = :setBy, area_key = :areaKey, set_ms = :setMs " +
            "WHERE cell_key = :cellKey AND set_by = :oldSetBy",
    )
    abstract suspend fun replaceRowOf(
        cellKey: String,
        oldSetBy: String,
        state: String,
        setBy: String,
        areaKey: String?,
        setMs: Long,
    ): Int

    @Query("SELECT * FROM tower_states WHERE cell_key = :cellKey")
    abstract suspend fun entity(cellKey: String): TowerStateEntity?

    @Query("SELECT * FROM tower_states WHERE cell_key IN (:cellKeys)")
    abstract suspend fun entities(cellKeys: List<String>): List<TowerStateEntity>

    @Query("SELECT * FROM tower_states ORDER BY set_ms DESC, cell_key")
    abstract suspend fun allEntities(): List<TowerStateEntity>

    @Query("SELECT * FROM tower_states ORDER BY set_ms DESC, cell_key")
    abstract fun observeEntities(): Flow<List<TowerStateEntity>>

    @Query("DELETE FROM tower_states WHERE cell_key = :cellKey")
    abstract suspend fun delete(cellKey: String): Int
}
