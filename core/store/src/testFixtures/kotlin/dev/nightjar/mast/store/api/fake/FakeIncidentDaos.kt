package dev.nightjar.mast.store.api.fake

import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.store.api.FindingEvidenceRow
import dev.nightjar.mast.store.api.FindingRow
import dev.nightjar.mast.store.api.IncidentActionRow
import dev.nightjar.mast.store.api.IncidentCellRow
import dev.nightjar.mast.store.api.IncidentDao
import dev.nightjar.mast.store.api.IncidentGateRow
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.IncidentSimRow
import dev.nightjar.mast.store.api.IncidentState
import kotlinx.coroutines.flow.Flow

private val newestOpenedFirst = compareBy<IncidentRow>({ it.openedMs }, { it.id }).reversed()

/** Incidents linked to the cell in any role, newest opened first. Shared with the cell history read model. */
internal fun Tables.incidentsForCellKey(cellKey: String): List<IncidentRow> {
    val ids = incidentCells.values().filter { it.cellKey == cellKey }.map { it.incidentId }.toSet()
    return ids.mapNotNull { incidents[it] }.sortedWith(newestOpenedFirst)
}

/** Incidents that overlap the range, ordered by opening time. Shared with the timeline read model. */
internal fun Tables.incidentsOverlapping(fromMs: Long, toMs: Long): List<IncidentRow> =
    incidents.values().filter { overlaps(it.openedMs, it.lastMs, fromMs, toMs) }
        .sortedWith(compareBy({ it.openedMs }, { it.id }))

/** In-memory [IncidentDao]. */
class FakeIncidentDao(private val db: FakeDatabase = FakeDatabase()) : IncidentDao {
    override suspend fun insertIncident(row: IncidentRow): Long = db.write { incidents.insert(row) }

    override suspend fun updateIncident(row: IncidentRow): Boolean = db.write { incidents.replace(row) }

    override suspend fun incident(id: Long): IncidentRow? = db.read { incidents[id] }

    override fun observeIncident(id: Long): Flow<IncidentRow?> = db.observe { incidents[id] }

    override suspend fun openIncidentBySignature(signatureHash: String, sinceMs: Long): IncidentRow? = db.read {
        incidents.values()
            .filter { it.signatureHash == signatureHash && it.state == IncidentState.OPEN && it.lastMs >= sinceMs }
            .maxWithOrNull(compareBy({ it.lastMs }, { it.id }))
    }

    override fun observeIncidents(state: String?): Flow<List<IncidentRow>> = db.observe {
        incidents.values().filter { state == null || it.state == state }.sortedWith(newestOpenedFirst)
    }

    override suspend fun incidentsBetween(fromMs: Long, toMs: Long): List<IncidentRow> =
        db.read { incidentsOverlapping(fromMs, toMs) }

    override suspend fun incidentsForCell(cellKey: String): List<IncidentRow> = db.read { incidentsForCellKey(cellKey) }

    override suspend fun deleteIncident(id: Long): Boolean = db.write {
        if (!incidents.delete(id)) return@write false
        incidentSims.deleteWhere { it.incidentId == id }
        incidentCells.deleteWhere { it.incidentId == id }
        incidentGates.deleteWhere { it.incidentId == id }
        incidentActions.deleteWhere { it.incidentId == id }
        deleteFindings { it.incidentId == id }
        pins.deleteWhere { it.incidentId == id }
        pinnedEvents.deleteWhere { it.incidentId == id }
        rawSlices.updateAll { if (it.incidentId == id) it.copy(incidentId = null) else it }
        notifications.updateAll { if (it.incidentId == id) it.copy(incidentId = null) else it }
        true
    }

    override suspend fun addSims(incidentId: Long, simIds: Collection<Long>) = db.write {
        checkIncident(incidentId, "incident_sims")
        simIds.forEach { checkSim(it, "incident_sims") }
        simIds.forEach { incidentSims.putIfAbsent(IncidentSimRow(incidentId, it)) }
    }

    override suspend fun simIds(incidentId: Long): List<Long> =
        db.read { incidentSims.values().filter { it.incidentId == incidentId }.map { it.simId }.sorted() }

    override suspend fun addCells(rows: List<IncidentCellRow>) = db.write {
        rows.forEach { checkIncident(it.incidentId, "incident_cells") }
        rows.forEach { incidentCells.putIfAbsent(it) }
    }

    override suspend fun cells(incidentId: Long): List<IncidentCellRow> =
        db.read { incidentCells.values().filter { it.incidentId == incidentId } }

    override suspend fun putGate(row: IncidentGateRow) = db.write {
        checkIncident(row.incidentId, "incident_gates")
        incidentGates.put(row)
    }

    override suspend fun gates(incidentId: Long): List<IncidentGateRow> =
        db.read { incidentGates.values().filter { it.incidentId == incidentId }.sortedBy { it.firedMs } }

    override suspend fun insertAction(row: IncidentActionRow): Long = db.write {
        checkIncident(row.incidentId, "incident_actions")
        checkJournal(row.journalTxn, "incident_actions")
        incidentActions.insert(row)
    }

    override suspend fun actions(incidentId: Long): List<IncidentActionRow> = db.read {
        incidentActions.values().filter { it.incidentId == incidentId }.sortedWith(compareBy({ it.tsMs }, { it.id }))
    }
}

/** In-memory [FindingDao]. */
class FakeFindingDao(private val db: FakeDatabase = FakeDatabase()) : FindingDao {
    private val byTime = compareBy<FindingRow>({ it.tsMs }, { it.id })

    override suspend fun insertFinding(row: FindingRow): Long = db.write {
        checkIncident(row.incidentId, "findings")
        checkSim(row.simId, "findings")
        checkReplayRun(row.replayRunId, "findings")
        findings.insert(row)
    }

    override suspend fun finding(id: Long): FindingRow? = db.read { findings[id] }

    override suspend fun assignIncident(findingIds: Collection<Long>, incidentId: Long) = db.write {
        checkIncident(incidentId, "findings")
        findingIds.forEach { id -> findings.update(id) { it.copy(incidentId = incidentId) } }
    }

    override suspend fun findingsForIncident(incidentId: Long): List<FindingRow> =
        db.read { findings.values().filter { it.incidentId == incidentId }.sortedWith(byTime) }

    override suspend fun findingsForReplay(replayRunId: Long): List<FindingRow> =
        db.read { findings.values().filter { it.replayRunId == replayRunId }.sortedWith(byTime) }

    override suspend fun findingsBySignal(signalId: String, fromMs: Long, toMs: Long): List<FindingRow> = db.read {
        findings.values()
            .filter { it.signalId == signalId && it.replayRunId == null && inRange(it.tsMs, fromMs, toMs) }
            .sortedWith(byTime)
    }

    override suspend fun insertEvidence(rows: List<FindingEvidenceRow>) = db.write {
        rows.forEach { checkFinding(it.findingId, "finding_evidence") }
        rows.forEach { findingEvidence.putIfAbsent(it) }
    }

    override suspend fun evidence(findingId: Long): List<FindingEvidenceRow> =
        db.read { findingEvidence.values().filter { it.findingId == findingId }.sortedBy { it.seq } }
}
