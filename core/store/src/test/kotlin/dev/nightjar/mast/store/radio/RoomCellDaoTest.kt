package dev.nightjar.mast.store.radio

import android.database.sqlite.SQLiteConstraintException
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.CellKey
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.CellSightingRow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
class RoomCellDaoTest {
    private lateinit var db: RadioTestDatabase
    private lateinit var dao: RoomCellDao

    @Before
    fun setUp() = runTest {
        db = RadioTestDatabase.create()
        dao = db.cellDao()
        db.insertSims(SIM_A)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun upsertCellReplacesTheRowWithTheSameKey() = runTest {
        dao.upsertCell(cell(KEY_A, lastSeenMs = 100))
        dao.upsertCell(cell(KEY_A, lastSeenMs = 200).copy(servingCount = 5, band = "B3"))

        val stored = dao.cell(KEY_A)
        assertThat(stored?.lastSeenMs).isEqualTo(200)
        assertThat(stored?.servingCount).isEqualTo(5)
        assertThat(stored?.band).isEqualTo("B3")
        assertThat(dao.cellsSeenSince(0)).hasSize(1)
    }

    @Test
    fun everyColumnSurvivesARoundTrip() = runTest {
        val row = CellRow(
            cellKey = KEY_A,
            netType = "lte",
            mcc = 1,
            mnc = 1,
            tacLac = 100,
            cid = 1_000_001,
            pci = 7,
            arfcn = 1650,
            band = "B3",
            firstSeenMs = 10,
            lastSeenMs = 20,
            servingCount = 3,
            neighbourCount = 4,
            approxLat = 0.5,
            approxLon = 0.25,
            approxAccM = 30.0,
            lastRsrp = -95.0,
            incidentCount = 1,
            towerListed = null,
        )
        dao.upsertCell(row)
        assertThat(dao.cell(KEY_A)).isEqualTo(row)
        assertThat(dao.cell("lte:001-01:100:9")).isNull()
    }

    @Test
    fun cellsSeenSinceIsMostRecentFirstAndInclusive() = runTest {
        dao.upsertCell(cell(KEY_A, lastSeenMs = 100))
        dao.upsertCell(cell(KEY_B, lastSeenMs = 300))
        dao.upsertCell(cell(KEY_LOCAL, lastSeenMs = 50))

        assertThat(dao.cellsSeenSince(100).map { it.cellKey }).containsExactly(KEY_B, KEY_A).inOrder()
        assertThat(dao.recentCells(2).map { it.cellKey }).containsExactly(KEY_B, KEY_A).inOrder()
    }

    @Test
    fun cellsByPciArfcnAndByAreaAreOrderedByKey() = runTest {
        dao.upsertCell(cell(KEY_B).copy(pci = 7, arfcn = 1650))
        dao.upsertCell(cell(KEY_A).copy(pci = 7, arfcn = 1650))
        dao.upsertCell(cell(KEY_LOCAL).copy(mcc = null, mnc = null, tacLac = null, pci = 7, arfcn = 300))

        assertThat(dao.cellsByPciArfcn(7, 1650).map { it.cellKey }).containsExactly(KEY_A, KEY_B).inOrder()
        assertThat(dao.cellsByArea(1, 1, 100).map { it.cellKey }).containsExactly(KEY_A, KEY_B).inOrder()
        assertThat(dao.cellsByArea(1, 1, 101)).isEmpty()
    }

    @Test
    fun sightingsUseAHalfOpenRangeAndTimeOrder() = runTest {
        val ids = dao.insertSightings(
            listOf(sighting(ts = 300), sighting(ts = 100), sighting(ts = 200, key = KEY_B), sighting(ts = 400)),
        )
        assertThat(ids).hasSize(4)
        assertThat(ids.toSet()).hasSize(4)

        val inRange = dao.sightings(KEY_A, fromMs = 100, toMs = 400)
        assertThat(inRange.map { it.tsMs }).containsExactly(100L, 300L).inOrder()
        assertThat(inRange.first().id).isEqualTo(ids[1])
    }

    @Test
    fun sightingWithoutSimIsAllowed() = runTest {
        dao.insertSightings(listOf(sighting(ts = 1).copy(simId = null)))
        assertThat(dao.sightings(KEY_A, 0, 10).single().simId).isNull()
    }

    @Test
    fun sightingWithUnknownSimIsRejected() = runTest {
        assertFailsWith<SQLiteConstraintException> {
            dao.insertSightings(listOf(sighting(ts = 1).copy(simId = 99)))
        }
    }

    @Test
    fun observeCellEmitsCurrentThenEachChange() = runTest {
        dao.observeCell(KEY_A).test {
            assertThat(awaitItem()).isNull()
            dao.upsertCell(cell(KEY_A, lastSeenMs = 100))
            assertThat(awaitItem()?.lastSeenMs).isEqualTo(100)
            dao.upsertCell(cell(KEY_A, lastSeenMs = 200))
            assertThat(awaitItem()?.lastSeenMs).isEqualTo(200)
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun cell(key: String, lastSeenMs: Long = 100) = CellRow(
        cellKey = key,
        netType = "lte",
        mcc = 1,
        mnc = 1,
        tacLac = 100,
        cid = key.substringAfterLast(':').toLong(),
        firstSeenMs = 0,
        lastSeenMs = lastSeenMs,
    )

    private fun sighting(ts: Long, key: String = KEY_A) =
        CellSightingRow(tsMs = ts, simId = SIM_A, cellKey = key, role = "serving", rsrp = -90.0)

    private companion object {
        val KEY_A = CellKey.global("lte", "001", "01", 100, 1)
        val KEY_B = CellKey.global("lte", "001", "01", 100, 2)
        val KEY_LOCAL = CellKey.local("lte", 300, 7)
    }
}
