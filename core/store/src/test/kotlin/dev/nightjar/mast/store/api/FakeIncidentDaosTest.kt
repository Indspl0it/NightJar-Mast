package dev.nightjar.mast.store.api

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.fake.FakeStore
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

class FakeIncidentDaosTest {
    private val store = FakeStore()

    @Test
    fun openIncidentBySignatureFindsTheNewestOpenMatch() = runTest {
        val dao = store.incidentDao
        dao.insertIncident(incident(openedMs = 100, lastMs = 200))
        val newer = dao.insertIncident(incident(openedMs = 150, lastMs = 300))
        dao.insertIncident(incident(openedMs = 160, lastMs = 400, state = IncidentState.CLOSED))
        dao.insertIncident(incident(openedMs = 170, lastMs = 500, signature = "other"))
        assertThat(dao.openIncidentBySignature("sig", sinceMs = 250)?.id).isEqualTo(newer)
        assertThat(dao.openIncidentBySignature("sig", sinceMs = 301)).isNull()
    }

    @Test
    fun incidentsBetweenAndObserveFilterByStateAndTime() = runTest {
        val dao = store.incidentDao
        val first = dao.insertIncident(incident(openedMs = 100, lastMs = 200))
        val second = dao.insertIncident(incident(openedMs = 300, lastMs = 400, state = IncidentState.CLOSED))
        assertThat(dao.incidentsBetween(200, 300).map { it.id }).containsExactly(first)
        assertThat(dao.incidentsBetween(0, 1_000).map { it.id }).containsExactly(first, second).inOrder()
        dao.observeIncidents(IncidentState.OPEN).test {
            assertThat(awaitItem().map { it.id }).containsExactly(first)
            dao.updateIncident(checkNotNull(dao.incident(first)).copy(state = IncidentState.CLOSED))
            assertThat(awaitItem()).isEmpty()
        }
        assertThat(dao.updateIncident(incident().copy(id = 99))).isFalse()
    }

    @Test
    fun deleteIncidentCascadesAndSetsNullAsTheSchemaSays() = runTest {
        val incidents = store.incidentDao
        val incidentId = incidents.insertIncident(incident())
        val simId = store.eventDao.upsertSim(sim())
        val eventId = store.eventDao.insertEvents(listOf(event(1, 150))).single()
        incidents.addSims(incidentId, listOf(simId, simId))
        incidents.addCells(listOf(IncidentCellRow(incidentId, "lte:001-01:10:1", "serving")))
        incidents.putGate(IncidentGateRow(incidentId, "corroboration", firedMs = 120))
        incidents.insertAction(
            IncidentActionRow(incidentId = incidentId, featureId = "block_2g", initiatedBy = "user", outcome = "applied", tsMs = 130),
        )
        val findingId = store.findingDao.insertFinding(finding(140, incidentId = incidentId))
        store.findingDao.insertEvidence(listOf(FindingEvidenceRow(findingId, eventId, 0)))
        store.pinRepository.pinIncidentWindow(incidentId, 100, 200)
        store.pinRepository.pinEvents(incidentId, listOf(eventId))
        store.notificationLogDao.insert(NotificationRow(tsMs = 150, incidentId = incidentId, kind = "incident"))
        assertThat(incidents.simIds(incidentId)).containsExactly(simId)

        assertThat(incidents.deleteIncident(incidentId)).isTrue()

        assertThat(incidents.simIds(incidentId)).isEmpty()
        assertThat(incidents.cells(incidentId)).isEmpty()
        assertThat(incidents.gates(incidentId)).isEmpty()
        assertThat(incidents.actions(incidentId)).isEmpty()
        assertThat(store.findingDao.finding(findingId)).isNull()
        assertThat(store.findingDao.evidence(findingId)).isEmpty()
        assertThat(store.pinDao.pinsForIncident(incidentId)).isEmpty()
        assertThat(store.pinDao.isEventPinned(eventId)).isFalse()
        assertThat(store.notificationLogDao.between(0, 1_000).single().incidentId).isNull()
        assertThat(store.eventDao.event(eventId)).isNotNull()
        assertThat(incidents.deleteIncident(incidentId)).isFalse()
    }

    @Test
    fun childRowsNeedAnExistingIncident() = runTest {
        val incidents = store.incidentDao
        assertFailsWith<IllegalArgumentException> { incidents.putGate(IncidentGateRow(99, "corroboration", firedMs = 1)) }
        assertFailsWith<IllegalArgumentException> { incidents.addCells(listOf(IncidentCellRow(99, "lte:001-01:10:1", "serving"))) }
        val incidentId = incidents.insertIncident(incident())
        assertFailsWith<IllegalArgumentException> { incidents.addSims(incidentId, listOf(42)) }
        assertFailsWith<IllegalArgumentException> {
            incidents.insertAction(
                IncidentActionRow(
                    incidentId = incidentId,
                    featureId = "block_2g",
                    journalTxn = "missing",
                    initiatedBy = "user",
                    outcome = "applied",
                    tsMs = 1,
                ),
            )
        }
        incidents.putGate(IncidentGateRow(incidentId, "corroboration", firedMs = 20))
        incidents.putGate(IncidentGateRow(incidentId, "corroboration", firedMs = 30))
        assertThat(incidents.gates(incidentId).single().firedMs).isEqualTo(30)
    }

    @Test
    fun findingsSplitLiveAndReplay() = runTest {
        val findings = store.findingDao
        val runId = store.replayDao.insertRun(
            ReplayRunRow(createdMs = 0, source = "capture", analyzers = "[]", state = ReplayState.QUEUED),
        )
        val live = findings.insertFinding(finding(10))
        findings.insertFinding(finding(20, replayRunId = runId))
        assertThat(findings.findingsBySignal("downgrade", 0, 100).map { it.id }).containsExactly(live)
        assertThat(findings.findingsForReplay(runId)).hasSize(1)
        val incidentId = store.incidentDao.insertIncident(incident())
        findings.assignIncident(listOf(live, 99), incidentId)
        assertThat(findings.findingsForIncident(incidentId).map { it.id }).containsExactly(live)
        assertFailsWith<IllegalArgumentException> { findings.insertFinding(finding(30, replayRunId = 99)) }
        assertFailsWith<IllegalArgumentException> { findings.insertEvidence(listOf(FindingEvidenceRow(99, 1, 0))) }
    }

    @Test
    fun evidenceIsOrderedBySeqAndIgnoresDuplicates() = runTest {
        val findingId = store.findingDao.insertFinding(finding(10))
        store.findingDao.insertEvidence(
            listOf(FindingEvidenceRow(findingId, 7, 1), FindingEvidenceRow(findingId, 5, 0), FindingEvidenceRow(findingId, 7, 1)),
        )
        assertThat(store.findingDao.evidence(findingId).map { it.eventId }).containsExactly(5L, 7L).inOrder()
    }
}
