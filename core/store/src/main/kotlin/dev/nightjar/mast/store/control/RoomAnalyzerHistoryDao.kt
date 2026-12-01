package dev.nightjar.mast.store.control

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import dev.nightjar.mast.store.api.AnalyzerHistoryDao
import dev.nightjar.mast.store.api.AnalyzerHistoryRow

/**
 * Room implementation of [AnalyzerHistoryDao] for `analyzer_history`.
 *
 * The abstract members are the SQL. Consumers use the [AnalyzerHistoryDao] functions only. No table
 * references `analyzer_history`, so REPLACE is a safe upsert on the primary key. Room runs a list
 * insert in one transaction.
 */
@Dao
abstract class RoomAnalyzerHistoryDao : AnalyzerHistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putEntities(entities: List<AnalyzerHistoryEntity>)

    @Query(
        "SELECT * FROM analyzer_history WHERE sim_slot = :simSlot AND length(payload) <= :maxBytes " +
            "ORDER BY analyzer_id",
    )
    abstract suspend fun entitiesForSlot(simSlot: Long, maxBytes: Int): List<AnalyzerHistoryEntity>

    @Query("DELETE FROM analyzer_history WHERE sim_slot = :simSlot AND length(payload) > :maxBytes")
    abstract suspend fun deleteLargerThan(simSlot: Long, maxBytes: Int): Int

    @Query("DELETE FROM analyzer_history WHERE analyzer_id = :analyzerId AND sim_slot = :simSlot")
    abstract suspend fun deleteEntity(analyzerId: String, simSlot: Long): Int

    override suspend fun upsertAll(rows: List<AnalyzerHistoryRow>) {
        for (row in rows) {
            require(row.payload.size <= AnalyzerHistoryRow.MAX_PAYLOAD_BYTES) {
                "History of ${row.analyzerId} is too large: ${row.payload.size} bytes"
            }
        }
        if (rows.isNotEmpty()) putEntities(rows.map { it.toEntity() })
    }

    override suspend fun forSlot(simSlot: Long): List<AnalyzerHistoryRow> =
        entitiesForSlot(simSlot, AnalyzerHistoryRow.MAX_PAYLOAD_BYTES).map { it.toRow() }

    override suspend fun deleteOversized(simSlot: Long): Int =
        deleteLargerThan(simSlot, AnalyzerHistoryRow.MAX_PAYLOAD_BYTES)

    override suspend fun delete(analyzerId: String, simSlot: Long): Boolean = deleteEntity(analyzerId, simSlot) > 0
}
