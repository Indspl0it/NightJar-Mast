package dev.nightjar.mast.store.incidents

import android.database.sqlite.SQLiteConstraintException
import dev.nightjar.mast.store.api.FindingEvidenceRow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomFindingDaoTest {
    private lateinit var db: IncidentTestDatabase
    private lateinit var dao: RoomFindingDao

    @Before
    fun setUp() {
        db = IncidentTestDatabase.create()
        dao = db.findingDao()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun insertedFindingReadsBackWithEveryField() = runTest {
        db.addSim(1)
        db.addReplayRun(7)
        val incidentId = db.incidentDao().insertIncident(incident())
        val row = finding(incidentId = incidentId, simId = 1, replayRunId = 7)
            .copy(gatesEvaluated = """[{"gate":"attach_window","fired":false}]""")

        val id = dao.insertFinding(row)

        assertEquals(row.copy(id = id), dao.finding(id))
        assertNull(dao.finding(id + 100))
    }

    @Test
    fun findingsWithMissingParentsAreRefused() = runTest {
        assertFailsWith<SQLiteConstraintException> { dao.insertFinding(finding(incidentId = 99)) }
        assertFailsWith<SQLiteConstraintException> { dao.insertFinding(finding(simId = 99)) }
        assertFailsWith<SQLiteConstraintException> { dao.insertFinding(finding(replayRunId = 99)) }
        assertFailsWith<SQLiteConstraintException> {
            dao.insertEvidence(listOf(FindingEvidenceRow(findingId = 99, eventId = 1, seq = 0)))
        }
    }

    @Test
    fun assignIncidentSetsKnownFindingsAndSkipsUnknownIds() = runTest {
        val incidentId = db.incidentDao().insertIncident(incident())
        val a = dao.insertFinding(finding(tsMs = 2_000))
        val b = dao.insertFinding(finding(tsMs = 1_000))
        val other = dao.insertFinding(finding(tsMs = 3_000))

        dao.assignIncident(listOf(a, b, 12_345L), incidentId)
        dao.assignIncident(emptyList(), incidentId)

        assertEquals(listOf(b, a), dao.findingsForIncident(incidentId).map { it.id })
        assertNull(dao.finding(other)?.incidentId)
    }

    @Test
    fun assignIncidentHandlesMoreIdsThanOneStatementTakes() = runTest {
        val incidentId = db.incidentDao().insertIncident(incident())
        val ids = (1..1_500).map { dao.insertFinding(finding(tsMs = it.toLong())) }

        dao.assignIncident(ids, incidentId)

        assertEquals(1_500, dao.findingsForIncident(incidentId).size)
    }

    @Test
    fun assignIncidentToMissingIncidentIsRefused() = runTest {
        val id = dao.insertFinding(finding())

        assertFailsWith<SQLiteConstraintException> { dao.assignIncident(listOf(id), 99) }
    }

    @Test
    fun findingsForReplayListsOnlyThatRun() = runTest {
        db.addReplayRun(1)
        db.addReplayRun(2)
        val one = dao.insertFinding(finding(replayRunId = 1, tsMs = 5))
        dao.insertFinding(finding(replayRunId = 2))
        dao.insertFinding(finding())

        assertEquals(listOf(one), dao.findingsForReplay(1).map { it.id })
    }

    @Test
    fun findingsBySignalListsLiveFindingsInTheHalfOpenRange() = runTest {
        db.addReplayRun(1)
        val atStart = dao.insertFinding(finding(signalId = "s", tsMs = 1_000))
        val inside = dao.insertFinding(finding(signalId = "s", tsMs = 1_500))
        dao.insertFinding(finding(signalId = "s", tsMs = 2_000)) // exclusive end
        dao.insertFinding(finding(signalId = "s", tsMs = 1_200, replayRunId = 1)) // replay, not live
        dao.insertFinding(finding(signalId = "other", tsMs = 1_200))

        assertEquals(listOf(atStart, inside), dao.findingsBySignal("s", 1_000, 2_000).map { it.id })
    }

    @Test
    fun evidenceIsLinkedOnceAndListedBySequence() = runTest {
        val id = dao.insertFinding(finding())
        val second = FindingEvidenceRow(findingId = id, eventId = 40, seq = 1)
        val first = FindingEvidenceRow(findingId = id, eventId = 41, seq = 0)

        dao.insertEvidence(listOf(second, first))
        dao.insertEvidence(listOf(first.copy(seq = 9)))
        dao.insertEvidence(emptyList())

        assertEquals(listOf(first, second), dao.evidence(id))
    }

    @Test
    fun evidenceNeedsNoEventRow() = runTest {
        // Events age out, so the evidence link keeps an event id that has no row.
        val id = dao.insertFinding(finding())

        dao.insertEvidence(listOf(FindingEvidenceRow(findingId = id, eventId = 987_654, seq = 0)))

        assertEquals(1, dao.evidence(id).size)
    }
}
