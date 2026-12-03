package dev.nightjar.mast.store.api

import kotlinx.coroutines.flow.Flow

/** Incidents and their child tables. Deleting an incident deletes its children. */
interface IncidentDao {
    suspend fun insertIncident(row: IncidentRow): Long

    /** Replaces the incident with the same id. Returns false when no such incident exists. */
    suspend fun updateIncident(row: IncidentRow): Boolean

    suspend fun incident(id: Long): IncidentRow?

    fun observeIncident(id: Long): Flow<IncidentRow?>

    /** The open incident with this folding key and `lastMs >= sinceMs`, the most recent first. */
    suspend fun openIncidentBySignature(signatureHash: String, sinceMs: Long): IncidentRow?

    /** Incidents, newest opened first. A null [state] means every state. */
    fun observeIncidents(state: String? = null): Flow<List<IncidentRow>>

    /** Incidents whose span from `openedMs` to `lastMs` overlaps the range, ordered by `openedMs`. */
    suspend fun incidentsBetween(fromMs: Long, toMs: Long): List<IncidentRow>

    /**
     * The incidents with `openedMs` in `[fromMs, toMs)`, newest opened first, then by id, at most
     * [limit]. The default reads the overlapping incidents; a database applies the range and the limit
     * in SQL.
     */
    suspend fun incidentsOpenedBetween(fromMs: Long, toMs: Long, limit: Int): List<IncidentRow> =
        incidentsBetween(fromMs, toMs)
            .filter { it.openedMs >= fromMs && it.openedMs < toMs }
            .sortedWith(compareByDescending<IncidentRow> { it.openedMs }.thenByDescending { it.id })
            .take(limit)

    /** The number of incidents with `openedMs` in `[fromMs, toMs)`. */
    suspend fun countOpenedBetween(fromMs: Long, toMs: Long): Int =
        incidentsBetween(fromMs, toMs).count { it.openedMs >= fromMs && it.openedMs < toMs }

    /** Incidents linked to the cell in any role, newest opened first. */
    suspend fun incidentsForCell(cellKey: String): List<IncidentRow>

    /**
     * Deletes the incident with its sims, cells, gates, actions, findings, pins and pinned events.
     * Slices and notifications keep their rows with the incident id set to null.
     * Returns false when no such incident exists.
     */
    suspend fun deleteIncident(id: Long): Boolean

    /** Links SIMs to the incident. Existing links are ignored. */
    suspend fun addSims(incidentId: Long, simIds: Collection<Long>)

    /** SIM ids linked to the incident, ascending. */
    suspend fun simIds(incidentId: Long): List<Long>

    /** Links cells to the incident. Existing links are ignored. */
    suspend fun addCells(rows: List<IncidentCellRow>)

    suspend fun cells(incidentId: Long): List<IncidentCellRow>

    /** Records a gate. A gate already recorded for the incident is replaced. */
    suspend fun putGate(row: IncidentGateRow)

    /** Gates of the incident, ordered by `firedMs`. */
    suspend fun gates(incidentId: Long): List<IncidentGateRow>

    suspend fun insertAction(row: IncidentActionRow): Long

    suspend fun actions(incidentId: Long): List<IncidentActionRow>
}

/** Findings and their evidence links. */
interface FindingDao {
    suspend fun insertFinding(row: FindingRow): Long

    suspend fun finding(id: Long): FindingRow?

    /** Sets the incident of each finding. Unknown ids are skipped. */
    suspend fun assignIncident(findingIds: Collection<Long>, incidentId: Long)

    suspend fun findingsForIncident(incidentId: Long): List<FindingRow>

    suspend fun findingsForReplay(replayRunId: Long): List<FindingRow>

    /** Live findings (no replay run) of one signal in the range. */
    suspend fun findingsBySignal(signalId: String, fromMs: Long, toMs: Long): List<FindingRow>

    /** Links events to findings. Existing pairs are ignored. */
    suspend fun insertEvidence(rows: List<FindingEvidenceRow>)

    /** Evidence of the finding, ordered by `seq`. */
    suspend fun evidence(findingId: Long): List<FindingEvidenceRow>
}
