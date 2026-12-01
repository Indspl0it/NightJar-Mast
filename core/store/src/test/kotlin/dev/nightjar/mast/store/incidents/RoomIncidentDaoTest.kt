package dev.nightjar.mast.store.incidents

import android.database.sqlite.SQLiteConstraintException
import app.cash.turbine.test
import dev.nightjar.mast.store.api.IncidentActionRow
import dev.nightjar.mast.store.api.IncidentCellRow
import dev.nightjar.mast.store.api.IncidentGateRow
import dev.nightjar.mast.store.api.IncidentState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomIncidentDaoTest {
    private lateinit var db: IncidentTestDatabase
    private lateinit var dao: RoomIncidentDao

    @Before
    fun setUp() {
        db = IncidentTestDatabase.create()
        dao = db.incidentDao()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun insertedIncidentReadsBackWithEveryField() = runTest {
        val row = incident().copy(
            closedMs = 3_000,
            foldCount = 4,
            userVerdict = "useful",
            userVerdictMs = 3_100,
            reviewedMs = 3_200,
        )
        val id = dao.insertIncident(row)

        assertEquals(row.copy(id = id), dao.incident(id))
    }

    @Test
    fun updateReplacesTheRowAndReportsUnknownIds() = runTest {
        val id = dao.insertIncident(incident())
        val closed = dao.incident(id)!!.copy(state = IncidentState.CLOSED, closedMs = 5_000, foldCount = 2)

        assertTrue(dao.updateIncident(closed))
        assertEquals(closed, dao.incident(id))
        assertFalse(dao.updateIncident(closed.copy(id = id + 100)))
    }

    @Test
    fun openIncidentBySignatureReturnsTheMostRecentOpenMatch() = runTest {
        dao.insertIncident(incident(signature = "a", lastMs = 2_000))
        val newer = dao.insertIncident(incident(signature = "a", lastMs = 4_000))
        dao.insertIncident(incident(signature = "a", lastMs = 9_000, state = IncidentState.CLOSED))
        dao.insertIncident(incident(signature = "b", lastMs = 9_000))

        assertEquals(newer, dao.openIncidentBySignature("a", sinceMs = 1_000)?.id)
        assertEquals(newer, dao.openIncidentBySignature("a", sinceMs = 4_000)?.id)
        assertNull(dao.openIncidentBySignature("a", sinceMs = 4_001))
        assertNull(dao.openIncidentBySignature("c", sinceMs = 0))
    }

    @Test
    fun incidentsBetweenReturnsOverlappingIncidentsByOpeningTime() = runTest {
        val early = dao.insertIncident(incident(openedMs = 100, lastMs = 1_000))
        val late = dao.insertIncident(incident(openedMs = 1_500, lastMs = 1_600))
        dao.insertIncident(incident(openedMs = 2_000, lastMs = 3_000)) // starts at the exclusive end
        dao.insertIncident(incident(openedMs = 10, lastMs = 999)) // ends before the range

        assertEquals(listOf(early, late), dao.incidentsBetween(1_000, 2_000).map { it.id })
    }

    @Test
    fun observeIncidentsFiltersByStateNewestFirst() = runTest {
        val first = dao.insertIncident(incident(openedMs = 1_000))
        dao.insertIncident(incident(openedMs = 2_000, state = IncidentState.CLOSED))

        dao.observeIncidents(IncidentState.OPEN).test {
            assertEquals(listOf(first), awaitItem().map { it.id })
            val second = dao.insertIncident(incident(openedMs = 3_000))
            assertEquals(listOf(second, first), awaitItem().map { it.id })
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(3, dao.observeIncidents().first().size)
    }

    @Test
    fun observeIncidentEmitsChangesAndDeletion() = runTest {
        val id = dao.insertIncident(incident())

        dao.observeIncident(id).test {
            assertEquals(1, awaitItem()?.foldCount)
            dao.updateIncident(dao.incident(id)!!.copy(foldCount = 2))
            assertEquals(2, awaitItem()?.foldCount)
            dao.deleteIncident(id)
            assertNull(awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun simsAreLinkedOnceAndListedAscending() = runTest {
        db.addSim(2)
        db.addSim(1)
        val id = dao.insertIncident(incident())

        dao.addSims(id, listOf(2L, 1L))
        dao.addSims(id, listOf(1L))
        dao.addSims(id, emptyList())

        assertEquals(listOf(1L, 2L), dao.simIds(id))
    }

    @Test
    fun linksToMissingParentsAreRefused() = runTest {
        db.addSim(1)
        val id = dao.insertIncident(incident())

        assertFailsWith<SQLiteConstraintException> { dao.addSims(id + 100, listOf(1L)) }
        assertFailsWith<SQLiteConstraintException> { dao.addSims(id, listOf(99L)) }
        assertFailsWith<SQLiteConstraintException> {
            dao.addCells(listOf(IncidentCellRow(id + 100, "lte:001-01:1:1", "serving")))
        }
        assertFailsWith<SQLiteConstraintException> {
            dao.putGate(IncidentGateRow(id + 100, "attach_window", firedMs = 1_000))
        }
        assertFailsWith<SQLiteConstraintException> {
            dao.insertAction(action(id, journalTxn = "missing-txn"))
        }
    }

    @Test
    fun cellsAreLinkedOncePerRoleAndFoundByCellKey() = runTest {
        val first = dao.insertIncident(incident(openedMs = 1_000))
        val second = dao.insertIncident(incident(openedMs = 2_000))
        dao.insertIncident(incident(openedMs = 3_000))
        val serving = IncidentCellRow(first, "gsm:001-01:1:1", "serving")
        val source = IncidentCellRow(first, "lte:001-01:1:1", "source")

        dao.addCells(listOf(serving, source, serving))
        dao.addCells(listOf(IncidentCellRow(second, "gsm:001-01:1:1", "target")))

        assertEquals(listOf(serving, source), dao.cells(first))
        assertEquals(listOf(second, first), dao.incidentsForCell("gsm:001-01:1:1").map { it.id })
        assertEquals(emptyList(), dao.incidentsForCell("nr:001-01:1:1"))
    }

    @Test
    fun putGateReplacesTheSameGateAndListsByFiringTime() = runTest {
        val id = dao.insertIncident(incident())

        dao.putGate(IncidentGateRow(id, "second_sim_witness", firedMs = 3_000, detail = "sim 2"))
        dao.putGate(IncidentGateRow(id, "attach_window", firedMs = 2_000))
        dao.putGate(IncidentGateRow(id, "second_sim_witness", firedMs = 1_000, detail = "sim 1"))

        assertEquals(
            listOf(
                IncidentGateRow(id, "second_sim_witness", firedMs = 1_000, detail = "sim 1"),
                IncidentGateRow(id, "attach_window", firedMs = 2_000),
            ),
            dao.gates(id),
        )
    }

    @Test
    fun actionsReadBackInTimeOrderWithJournalLink() = runTest {
        db.addJournalTxn("txn-1")
        val id = dao.insertIncident(incident())

        val later = dao.insertAction(action(id, tsMs = 2_000, journalTxn = "txn-1"))
        val earlier = dao.insertAction(action(id, tsMs = 1_000))

        assertEquals(
            listOf(
                action(id, tsMs = 1_000).copy(id = earlier),
                action(id, tsMs = 2_000, journalTxn = "txn-1").copy(id = later),
            ),
            dao.actions(id),
        )
    }

    @Test
    fun deleteIncidentReportsUnknownIds() = runTest {
        val id = dao.insertIncident(incident())

        assertTrue(dao.deleteIncident(id))
        assertFalse(dao.deleteIncident(id))
        assertNull(dao.incident(id))
    }

    private fun action(incidentId: Long, tsMs: Long = 1_000, journalTxn: String? = null) = IncidentActionRow(
        incidentId = incidentId,
        featureId = "block_2g",
        journalTxn = journalTxn,
        initiatedBy = "user",
        outcome = "applied",
        tsMs = tsMs,
    )
}
