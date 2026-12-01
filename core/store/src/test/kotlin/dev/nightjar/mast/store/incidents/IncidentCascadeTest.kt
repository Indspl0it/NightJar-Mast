package dev.nightjar.mast.store.incidents

import dev.nightjar.mast.store.api.FindingEvidenceRow
import dev.nightjar.mast.store.api.IncidentActionRow
import dev.nightjar.mast.store.api.IncidentCellRow
import dev.nightjar.mast.store.api.IncidentGateRow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Deleting a parent row removes or detaches its children as the schema says. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IncidentCascadeTest {
    private lateinit var db: IncidentTestDatabase

    @Before
    fun setUp() {
        db = IncidentTestDatabase.create()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun deletingAnIncidentDeletesItsChildren() = runTest {
        val incidents = db.incidentDao()
        val findings = db.findingDao()
        db.addSim(1)
        db.addJournalTxn("txn-1")
        val doomed = incidents.insertIncident(incident(signature = "doomed"))
        val kept = incidents.insertIncident(incident(signature = "kept"))
        for (id in listOf(doomed, kept)) {
            incidents.addSims(id, listOf(1L))
            incidents.addCells(listOf(IncidentCellRow(id, "lte:001-01:1:1", "serving")))
            incidents.putGate(IncidentGateRow(id, "attach_window", firedMs = 1_000))
            incidents.insertAction(
                IncidentActionRow(
                    incidentId = id,
                    featureId = "block_2g",
                    journalTxn = "txn-1",
                    initiatedBy = "policy",
                    outcome = "applied",
                    tsMs = 1_000,
                ),
            )
        }
        val doomedFinding = findings.insertFinding(finding(incidentId = doomed))
        val keptFinding = findings.insertFinding(finding(incidentId = kept))
        findings.insertEvidence(
            listOf(
                FindingEvidenceRow(doomedFinding, eventId = 1, seq = 0),
                FindingEvidenceRow(keptFinding, eventId = 2, seq = 0),
            ),
        )

        assertTrue(incidents.deleteIncident(doomed))

        assertEquals(emptyList(), incidents.simIds(doomed))
        assertEquals(emptyList(), incidents.cells(doomed))
        assertEquals(emptyList(), incidents.gates(doomed))
        assertEquals(emptyList(), incidents.actions(doomed))
        assertNull(findings.finding(doomedFinding))
        assertEquals(emptyList(), findings.evidence(doomedFinding))

        assertEquals(listOf(1L), incidents.simIds(kept))
        assertEquals(1, incidents.cells(kept).size)
        assertEquals(1, incidents.gates(kept).size)
        assertEquals(1, incidents.actions(kept).size)
        assertNotNull(findings.finding(keptFinding))
        assertEquals(1, findings.evidence(keptFinding).size)
    }

    @Test
    fun deletingAReplayRunDeletesItsFindingsAndTheirEvidence() = runTest {
        val findings = db.findingDao()
        db.addReplayRun(5)
        val replayed = findings.insertFinding(finding(replayRunId = 5))
        val live = findings.insertFinding(finding())
        findings.insertEvidence(listOf(FindingEvidenceRow(replayed, eventId = 1, seq = 0)))

        db.exec("DELETE FROM replay_runs WHERE id = ?", 5L)

        assertNull(findings.finding(replayed))
        assertEquals(emptyList(), findings.evidence(replayed))
        assertNotNull(findings.finding(live))
    }
}
