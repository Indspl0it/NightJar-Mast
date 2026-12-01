package dev.nightjar.mast.store.publicdata

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import dev.nightjar.mast.store.api.DataPackDao
import dev.nightjar.mast.store.api.DataPackRow
import dev.nightjar.mast.store.api.TileBoxRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [DataPackDao] for `data_packs` and `tile_boxes`.
 *
 * The abstract members are the SQL. Consumers use the [DataPackDao] functions only.
 */
@Dao
abstract class RoomDataPackDao : DataPackDao {

    // ----- data_packs -----

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertPackEntity(entity: DataPackEntity): Long

    @Query("UPDATE data_packs SET state = :state, reject_reason = :rejectReason WHERE id = :id")
    abstract suspend fun updatePackState(id: Long, state: String, rejectReason: String?): Int

    @Query("SELECT * FROM data_packs WHERE pack_key = :packKey AND state = 'active' ORDER BY version DESC LIMIT 1")
    abstract suspend fun activePackEntity(packKey: String): DataPackEntity?

    @Query("SELECT * FROM data_packs WHERE pack_key = :packKey ORDER BY version DESC")
    abstract suspend fun packEntities(packKey: String): List<DataPackEntity>

    @Query("DELETE FROM data_packs WHERE pack_key = :packKey")
    abstract suspend fun deletePacksByKey(packKey: String): Int

    /** A second pack with the same key and version breaks the unique index and throws [IllegalArgumentException]. */
    override suspend fun insertPack(row: DataPackRow): Long =
        try {
            insertPackEntity(row.toEntity())
        } catch (e: SQLiteConstraintException) {
            throw IllegalArgumentException("data_packs (${row.packKey}, ${row.version}) exists", e)
        }

    override suspend fun setPackState(id: Long, state: String, rejectReason: String?): Boolean =
        updatePackState(id, state, rejectReason) > 0

    override suspend fun activePack(packKey: String): DataPackRow? = activePackEntity(packKey)?.toRow()

    override suspend fun packs(packKey: String): List<DataPackRow> = packEntities(packKey).map { it.toRow() }

    override suspend fun deletePacks(packKey: String): Int = deletePacksByKey(packKey)

    // ----- tile_boxes -----

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertBoxEntity(entity: TileBoxEntity): Long

    @Update
    abstract suspend fun updateBoxEntity(entity: TileBoxEntity): Int

    @Query("SELECT * FROM tile_boxes WHERE id = :id")
    abstract suspend fun boxEntity(id: Long): TileBoxEntity?

    @Query("DELETE FROM tile_boxes WHERE id = :id")
    abstract suspend fun deleteBoxById(id: Long): Int

    @Query("SELECT * FROM tile_boxes ORDER BY id")
    abstract fun observeBoxEntities(): Flow<List<TileBoxEntity>>

    override suspend fun insertBox(row: TileBoxRow): Long = insertBoxEntity(row.toEntity())

    override suspend fun updateBox(row: TileBoxRow): Boolean = updateBoxEntity(row.toEntity()) > 0

    override suspend fun box(id: Long): TileBoxRow? = boxEntity(id)?.toRow()

    override suspend fun deleteBox(id: Long): Boolean = deleteBoxById(id) > 0

    override fun observeBoxes(): Flow<List<TileBoxRow>> = observeBoxEntities().map { list -> list.map { it.toRow() } }
}
