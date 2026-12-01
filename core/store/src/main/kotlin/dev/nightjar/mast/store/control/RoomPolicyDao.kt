package dev.nightjar.mast.store.control

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import dev.nightjar.mast.store.api.DesiredStateRow
import dev.nightjar.mast.store.api.PolicyDao
import dev.nightjar.mast.store.api.PolicyOverrideRow
import dev.nightjar.mast.store.api.PolicyStateRow
import dev.nightjar.mast.store.api.PolicyTriggerRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [PolicyDao] for `policy_state`, `policy_overrides`, `policy_triggers`
 * and `desired_state`.
 *
 * The abstract members are the SQL. Consumers use the [PolicyDao] functions only. No table
 * references these tables, so REPLACE is a safe upsert on their primary keys.
 */
@Dao
abstract class RoomPolicyDao : PolicyDao {

    // ----- policy_state -----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putStateEntity(entity: PolicyStateEntity)

    @Query("SELECT * FROM policy_state WHERE sim_id = :simId")
    abstract suspend fun stateEntity(simId: Long): PolicyStateEntity?

    @Query("SELECT * FROM policy_state ORDER BY sim_id")
    abstract fun observeStateEntities(): Flow<List<PolicyStateEntity>>

    override suspend fun upsertState(row: PolicyStateRow) = putStateEntity(row.toEntity())

    override suspend fun state(simId: Long): PolicyStateRow? = stateEntity(simId)?.toRow()

    override fun observeStates(): Flow<List<PolicyStateRow>> =
        observeStateEntities().map { list -> list.map { it.toRow() } }

    // ----- policy_overrides -----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putOverrideEntity(entity: PolicyOverrideEntity)

    @Query("DELETE FROM policy_overrides WHERE sim_id = :simId AND feature_id = :featureId")
    abstract suspend fun deleteOverrideEntity(simId: Long, featureId: String): Int

    @Query("SELECT * FROM policy_overrides ORDER BY sim_id, feature_id")
    abstract fun observeOverrideEntities(): Flow<List<PolicyOverrideEntity>>

    override suspend fun upsertOverride(row: PolicyOverrideRow) = putOverrideEntity(row.toEntity())

    override suspend fun deleteOverride(simId: Long, featureId: String): Boolean =
        deleteOverrideEntity(simId, featureId) > 0

    override fun observeOverrides(): Flow<List<PolicyOverrideRow>> =
        observeOverrideEntities().map { list -> list.map { it.toRow() } }

    // ----- policy_triggers -----

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertTriggerEntity(entity: PolicyTriggerEntity): Long

    @Update(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun updateTriggerEntity(entity: PolicyTriggerEntity): Int

    @Query("DELETE FROM policy_triggers WHERE id = :id")
    abstract suspend fun deleteTriggerById(id: Long): Int

    @Query("SELECT * FROM policy_triggers ORDER BY id")
    abstract fun observeTriggerEntities(): Flow<List<PolicyTriggerEntity>>

    override suspend fun insertTrigger(row: PolicyTriggerRow): Long = insertTriggerEntity(row.toEntity())

    override suspend fun updateTrigger(row: PolicyTriggerRow): Boolean = updateTriggerEntity(row.toEntity()) > 0

    override suspend fun deleteTrigger(id: Long): Boolean = deleteTriggerById(id) > 0

    override fun observeTriggers(): Flow<List<PolicyTriggerRow>> =
        observeTriggerEntities().map { list -> list.map { it.toRow() } }

    // ----- desired_state -----

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertDesiredEntities(entities: List<DesiredStateEntity>)

    @Query("DELETE FROM desired_state WHERE sim_id = :simId")
    abstract suspend fun deleteDesiredForSim(simId: Long): Int

    @Query("SELECT * FROM desired_state WHERE sim_id = :simId ORDER BY feature_id")
    abstract suspend fun desiredEntities(simId: Long): List<DesiredStateEntity>

    @Query("SELECT * FROM desired_state WHERE sim_id = :simId ORDER BY feature_id")
    abstract fun observeDesiredEntities(simId: Long): Flow<List<DesiredStateEntity>>

    /**
     * Deletes and inserts in one transaction, so a reader never sees a partial desired state.
     * A row with another sim id throws [IllegalArgumentException] and changes nothing.
     */
    @Transaction
    override suspend fun replaceDesiredState(simId: Long, rows: List<DesiredStateRow>) {
        require(rows.all { it.simId == simId }) { "desired_state rows must all have sim id $simId" }
        deleteDesiredForSim(simId)
        if (rows.isNotEmpty()) insertDesiredEntities(rows.map { it.toEntity() })
    }

    override suspend fun desiredState(simId: Long): List<DesiredStateRow> = desiredEntities(simId).map { it.toRow() }

    override fun observeDesiredState(simId: Long): Flow<List<DesiredStateRow>> =
        observeDesiredEntities(simId).map { list -> list.map { it.toRow() } }
}
