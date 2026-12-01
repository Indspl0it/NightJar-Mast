package dev.nightjar.mast.store.incidents

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import dev.nightjar.mast.store.api.IncidentActionRow
import dev.nightjar.mast.store.api.IncidentCellRow
import dev.nightjar.mast.store.api.IncidentDao
import dev.nightjar.mast.store.api.IncidentGateRow
import dev.nightjar.mast.store.api.IncidentRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [IncidentDao].
 *
 * Child rows go away with their incident through the `ON DELETE CASCADE` foreign keys of the schema,
 * so [deleteIncident] is one statement. Rows that only point at the incident (slices, notifications,
 * and similar) keep their row with the incident id set to null (`ON DELETE SET NULL`).
 */
@Dao
abstract class RoomIncidentDao : IncidentDao {

    // ----- Room statements -----

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertIncidentEntity(entity: IncidentEntity): Long

    @Update(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun updateIncidentEntity(entity: IncidentEntity): Int

    @Query("SELECT * FROM incidents WHERE id = :id")
    abstract suspend fun incidentEntity(id: Long): IncidentEntity?

    @Query("SELECT * FROM incidents WHERE id = :id")
    abstract fun observeIncidentEntity(id: Long): Flow<IncidentEntity?>

    @Query(
        """
        SELECT * FROM incidents
        WHERE signature_hash = :signatureHash AND state = 'open' AND last_ms >= :sinceMs
        ORDER BY last_ms DESC, id DESC
        LIMIT 1
        """,
    )
    abstract suspend fun openIncidentEntityBySignature(signatureHash: String, sinceMs: Long): IncidentEntity?

    @Query(
        """
        SELECT * FROM incidents
        WHERE (:state IS NULL OR state = :state)
        ORDER BY opened_ms DESC, id DESC
        """,
    )
    abstract fun observeIncidentEntities(state: String?): Flow<List<IncidentEntity>>

    @Query(
        """
        SELECT * FROM incidents
        WHERE opened_ms < :toMs AND last_ms >= :fromMs
        ORDER BY opened_ms, id
        """,
    )
    abstract suspend fun incidentEntitiesBetween(fromMs: Long, toMs: Long): List<IncidentEntity>

    @Query(
        """
        SELECT * FROM incidents
        WHERE id IN (SELECT incident_id FROM incident_cells WHERE cell_key = :cellKey)
        ORDER BY opened_ms DESC, id DESC
        """,
    )
    abstract suspend fun incidentEntitiesForCell(cellKey: String): List<IncidentEntity>

    @Query("DELETE FROM incidents WHERE id = :id")
    abstract suspend fun deleteIncidentById(id: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertSimEntities(entities: List<IncidentSimEntity>)

    @Query("SELECT sim_id FROM incident_sims WHERE incident_id = :incidentId ORDER BY sim_id")
    abstract suspend fun simIdsOf(incidentId: Long): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertCellEntities(entities: List<IncidentCellEntity>)

    @Query("SELECT * FROM incident_cells WHERE incident_id = :incidentId ORDER BY cell_key, role")
    abstract suspend fun cellEntities(incidentId: Long): List<IncidentCellEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertGateEntity(entity: IncidentGateEntity)

    @Query("SELECT * FROM incident_gates WHERE incident_id = :incidentId ORDER BY fired_ms, gate_id")
    abstract suspend fun gateEntities(incidentId: Long): List<IncidentGateEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertActionEntity(entity: IncidentActionEntity): Long

    @Query("SELECT * FROM incident_actions WHERE incident_id = :incidentId ORDER BY ts_ms, id")
    abstract suspend fun actionEntities(incidentId: Long): List<IncidentActionEntity>

    // ----- IncidentDao -----

    override suspend fun insertIncident(row: IncidentRow): Long = insertIncidentEntity(row.toEntity())

    override suspend fun updateIncident(row: IncidentRow): Boolean = updateIncidentEntity(row.toEntity()) > 0

    override suspend fun incident(id: Long): IncidentRow? = incidentEntity(id)?.toRow()

    override fun observeIncident(id: Long): Flow<IncidentRow?> = observeIncidentEntity(id).map { it?.toRow() }

    override suspend fun openIncidentBySignature(signatureHash: String, sinceMs: Long): IncidentRow? =
        openIncidentEntityBySignature(signatureHash, sinceMs)?.toRow()

    override fun observeIncidents(state: String?): Flow<List<IncidentRow>> =
        observeIncidentEntities(state).map { list -> list.map { it.toRow() } }

    override suspend fun incidentsBetween(fromMs: Long, toMs: Long): List<IncidentRow> =
        incidentEntitiesBetween(fromMs, toMs).map { it.toRow() }

    override suspend fun incidentsForCell(cellKey: String): List<IncidentRow> =
        incidentEntitiesForCell(cellKey).map { it.toRow() }

    override suspend fun deleteIncident(id: Long): Boolean = deleteIncidentById(id) > 0

    override suspend fun addSims(incidentId: Long, simIds: Collection<Long>) {
        if (simIds.isEmpty()) return
        insertSimEntities(simIds.map { IncidentSimEntity(incidentId = incidentId, simId = it) })
    }

    override suspend fun simIds(incidentId: Long): List<Long> = simIdsOf(incidentId)

    override suspend fun addCells(rows: List<IncidentCellRow>) {
        if (rows.isEmpty()) return
        insertCellEntities(rows.map { it.toEntity() })
    }

    override suspend fun cells(incidentId: Long): List<IncidentCellRow> = cellEntities(incidentId).map { it.toRow() }

    override suspend fun putGate(row: IncidentGateRow) = upsertGateEntity(row.toEntity())

    override suspend fun gates(incidentId: Long): List<IncidentGateRow> = gateEntities(incidentId).map { it.toRow() }

    override suspend fun insertAction(row: IncidentActionRow): Long = insertActionEntity(row.toEntity())

    override suspend fun actions(incidentId: Long): List<IncidentActionRow> =
        actionEntities(incidentId).map { it.toRow() }
}
