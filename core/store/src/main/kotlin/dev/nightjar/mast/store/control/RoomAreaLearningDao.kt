package dev.nightjar.mast.store.control

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import dev.nightjar.mast.store.api.AreaDayRef
import dev.nightjar.mast.store.api.AreaDayRow
import dev.nightjar.mast.store.api.AreaLearningDao

/**
 * Room implementation of [AreaLearningDao] for `area_learning`.
 *
 * The abstract members are the SQL. Consumers use the [AreaLearningDao] functions only. No table
 * references `area_learning`. A day is never changed, so an insert that finds the row keeps it.
 */
@Dao
abstract class RoomAreaLearningDao : AreaLearningDao {
    @Query("SELECT * FROM area_learning WHERE iccid_hash = :iccidHash ORDER BY area_key, day")
    abstract suspend fun entitiesForSim(iccidHash: String): List<AreaLearningEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertAll(entities: List<AreaLearningEntity>)

    @Query("DELETE FROM area_learning WHERE iccid_hash = :iccidHash AND area_key = :areaKey")
    abstract suspend fun deleteArea(iccidHash: String, areaKey: String): Int

    @Query("DELETE FROM area_learning WHERE iccid_hash = :iccidHash")
    abstract override suspend fun deleteSim(iccidHash: String): Int

    @Query(
        "DELETE FROM area_learning WHERE iccid_hash NOT IN (:keepSims) AND iccid_hash IN " +
            "(SELECT iccid_hash FROM area_learning GROUP BY iccid_hash HAVING MAX(day) < :beforeDay)",
    )
    abstract suspend fun deleteOldSims(keepSims: List<String>, beforeDay: Long): Int

    override suspend fun forSim(iccidHash: String): List<AreaDayRow> =
        entitiesForSim(iccidHash).map { it.toRow() }

    @Transaction
    override suspend fun apply(deleteAreas: Collection<AreaDayRef>, inserts: Collection<AreaDayRow>) {
        for (ref in deleteAreas) deleteArea(ref.iccidHash, ref.areaKey)
        if (inserts.isNotEmpty()) insertAll(inserts.map { it.toEntity() })
    }

    override suspend fun purge(keepSims: Collection<String>, beforeDay: Long): Int =
        deleteOldSims(keepSims.toList(), beforeDay)
}
