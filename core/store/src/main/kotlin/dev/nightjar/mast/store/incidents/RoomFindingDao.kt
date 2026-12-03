package dev.nightjar.mast.store.incidents

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.store.api.FindingEvidenceRow
import dev.nightjar.mast.store.api.FindingRow

/**
 * Room implementation of [FindingDao].
 *
 * A finding goes away with its incident or its replay run (`ON DELETE CASCADE`), and its evidence links
 * go away with the finding.
 */
@Dao
abstract class RoomFindingDao : FindingDao {

    // ----- Room statements -----

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertFindingEntity(entity: FindingEntity): Long

    @Query("SELECT * FROM findings WHERE id = :id")
    abstract suspend fun findingEntity(id: Long): FindingEntity?

    @Query("UPDATE findings SET incident_id = :incidentId WHERE id IN (:findingIds)")
    abstract suspend fun setIncident(findingIds: List<Long>, incidentId: Long)

    @Query("SELECT * FROM findings WHERE incident_id = :incidentId ORDER BY ts_ms, id")
    abstract suspend fun findingEntitiesForIncident(incidentId: Long): List<FindingEntity>

    @Query("SELECT * FROM findings WHERE replay_run_id = :replayRunId ORDER BY ts_ms, id")
    abstract suspend fun findingEntitiesForReplay(replayRunId: Long): List<FindingEntity>

    @Query(
        """
        SELECT * FROM findings
        WHERE signal_id = :signalId AND replay_run_id IS NULL AND ts_ms >= :fromMs AND ts_ms < :toMs
        ORDER BY ts_ms, id
        """,
    )
    abstract suspend fun liveFindingEntitiesBySignal(signalId: String, fromMs: Long, toMs: Long): List<FindingEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertEvidenceEntities(entities: List<FindingEvidenceEntity>)

    @Query("SELECT * FROM finding_evidence WHERE finding_id = :findingId ORDER BY seq, event_id")
    abstract suspend fun evidenceEntities(findingId: Long): List<FindingEvidenceEntity>

    @Query("SELECT * FROM findings WHERE incident_id IN (:incidentIds) ORDER BY incident_id, ts_ms, id")
    abstract suspend fun findingEntitiesForIncidents(incidentIds: List<Long>): List<FindingEntity>

    @Query("SELECT * FROM finding_evidence WHERE finding_id IN (:findingIds) ORDER BY finding_id, seq, event_id")
    abstract suspend fun evidenceEntitiesForFindings(findingIds: List<Long>): List<FindingEvidenceEntity>

    // ----- Batch reads -----

    /** The findings of each incident in [incidentIds], ordered by time then insertion order. */
    suspend fun findingsForIncidents(incidentIds: Collection<Long>): Map<Long, List<FindingRow>> =
        incidentIds.distinct().chunked(MAX_IDS_PER_STATEMENT)
            .flatMap { chunk -> findingEntitiesForIncidents(chunk) }
            .map { it.toRow() }
            .groupBy { it.incidentId ?: 0L }

    /** The evidence links of each finding in [findingIds], ordered by sequence. */
    suspend fun evidenceForFindings(findingIds: Collection<Long>): Map<Long, List<FindingEvidenceRow>> =
        findingIds.distinct().chunked(MAX_IDS_PER_STATEMENT)
            .flatMap { chunk -> evidenceEntitiesForFindings(chunk) }
            .map { it.toRow() }
            .groupBy { it.findingId }

    // ----- FindingDao -----

    override suspend fun insertFinding(row: FindingRow): Long = insertFindingEntity(row.toEntity())

    override suspend fun finding(id: Long): FindingRow? = findingEntity(id)?.toRow()

    override suspend fun assignIncident(findingIds: Collection<Long>, incidentId: Long) {
        if (findingIds.isEmpty()) return
        // SQLite limits the number of bound parameters, so large id sets go in chunks.
        findingIds.toList().chunked(MAX_IDS_PER_STATEMENT).forEach { setIncident(it, incidentId) }
    }

    override suspend fun findingsForIncident(incidentId: Long): List<FindingRow> =
        findingEntitiesForIncident(incidentId).map { it.toRow() }

    override suspend fun findingsForReplay(replayRunId: Long): List<FindingRow> =
        findingEntitiesForReplay(replayRunId).map { it.toRow() }

    override suspend fun findingsBySignal(signalId: String, fromMs: Long, toMs: Long): List<FindingRow> =
        liveFindingEntitiesBySignal(signalId, fromMs, toMs).map { it.toRow() }

    override suspend fun insertEvidence(rows: List<FindingEvidenceRow>) {
        if (rows.isEmpty()) return
        insertEvidenceEntities(rows.map { it.toEntity() })
    }

    override suspend fun evidence(findingId: Long): List<FindingEvidenceRow> =
        evidenceEntities(findingId).map { it.toRow() }

    private companion object {
        /** Below the SQLite default limit of 999 bound parameters, with one left for the incident id. */
        const val MAX_IDS_PER_STATEMENT = 900
    }
}
