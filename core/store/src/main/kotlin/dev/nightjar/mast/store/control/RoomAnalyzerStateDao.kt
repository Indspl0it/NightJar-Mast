package dev.nightjar.mast.store.control

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import dev.nightjar.mast.store.api.AnalyzerStateDao
import dev.nightjar.mast.store.api.AnalyzerStateRow

/**
 * Room implementation of [AnalyzerStateDao] for `analyzer_state`.
 *
 * The abstract members are the SQL. Consumers use the [AnalyzerStateDao] functions only.
 */
@Dao
abstract class RoomAnalyzerStateDao : AnalyzerStateDao {

    /** No table references analyzer_state, so REPLACE is a safe upsert on the primary key. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putEntity(entity: AnalyzerStateEntity)

    @Query("SELECT * FROM analyzer_state WHERE analyzer_id = :analyzerId AND sim_id = :simId")
    abstract suspend fun entity(analyzerId: String, simId: Long): AnalyzerStateEntity?

    @Query("SELECT * FROM analyzer_state WHERE analyzer_id = :analyzerId ORDER BY sim_id")
    abstract suspend fun entitiesForAnalyzer(analyzerId: String): List<AnalyzerStateEntity>

    @Query("DELETE FROM analyzer_state WHERE analyzer_id = :analyzerId AND sim_id = :simId")
    abstract suspend fun deleteEntity(analyzerId: String, simId: Long): Int

    override suspend fun upsert(row: AnalyzerStateRow) = putEntity(row.toEntity())

    override suspend fun get(analyzerId: String, simId: Long): AnalyzerStateRow? = entity(analyzerId, simId)?.toRow()

    override suspend fun forAnalyzer(analyzerId: String): List<AnalyzerStateRow> =
        entitiesForAnalyzer(analyzerId).map { it.toRow() }

    override suspend fun delete(analyzerId: String, simId: Long): Boolean = deleteEntity(analyzerId, simId) > 0
}
