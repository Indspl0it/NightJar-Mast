package dev.nightjar.mast.store.repo

import dev.nightjar.mast.core.api.model.entity.CellRole
import dev.nightjar.mast.core.api.model.entity.CellSighting
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.CellKey
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.towers.CellDays
import java.time.ZoneId
import java.util.TimeZone
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The calendar days of cell sightings: counted without a position fix, once for each day, kept after the sightings go. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomCellDaysTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomCellStore
    private lateinit var savedZone: TimeZone

    private val keyA = CellKey.global("lte", "001", "01", 1, 100)
    private val keyB = CellKey.global("lte", "001", "01", 1, 200)

    @Before
    fun setUp() {
        savedZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomCellStore(db)
    }

    @After
    fun tearDown() {
        db.close()
        TimeZone.setDefault(savedZone)
    }

    private fun sighting(tsMs: Long, key: String = keyA, lat: Double? = null, lon: Double? = null) =
        CellSighting(tsMs = tsMs, sim = null, cellKey = key, role = CellRole.SERVING, rsrp = -95.0, lat = lat, lon = lon)

    private fun at(day: Long, hour: Int = 12): Long = day * DAY_MS + hour * HOUR_MS

    @Test
    fun aCellNeverSeenHasNoDays() = runTest {
        assertEquals(0, store.seenDays(keyA))
    }

    @Test
    fun sightingsWithoutAPositionFixCountAsDays() = runTest {
        store.upsertSighting(sighting(at(100)))
        store.upsertSighting(sighting(at(101)))
        store.upsertSighting(sighting(at(105)))
        assertEquals(3, store.seenDays(keyA))
    }

    @Test
    fun manySightingsOnOneDayCountOnce() = runTest {
        for (hour in 0..23) store.upsertSighting(sighting(at(100, hour)))
        assertEquals(1, store.seenDays(keyA))
    }

    @Test
    fun theDayChangesAtLocalMidnight() = runTest {
        store.upsertSighting(sighting(at(100, 23) + 55 * 60_000L))
        store.upsertSighting(sighting(at(101, 0) + 5 * 60_000L))
        assertEquals(2, store.seenDays(keyA))
    }

    @Test
    fun eachCellHasItsOwnCount() = runTest {
        store.upsertSighting(sighting(at(100), keyA))
        store.upsertSighting(sighting(at(101), keyA))
        store.upsertSighting(sighting(at(100), keyB))
        assertEquals(2, store.seenDays(keyA))
        assertEquals(1, store.seenDays(keyB))
    }

    @Test
    fun theDaysOfManyCellsComeFromOneGroupedReadAndAgreeWithTheOneByOneCount() = runTest {
        val keyC = CellKey.global("lte", "001", "01", 1, 300)
        store.upsertSighting(sighting(at(100), keyA))
        store.upsertSighting(sighting(at(101), keyA))
        store.upsertSighting(sighting(at(102), keyA))
        store.upsertSighting(sighting(at(100), keyB))

        val counts = store.seenDaysOf(listOf(keyA, keyB, keyC, keyA))

        // A cell that was never seen is not in the map, and a repeated key counts once.
        assertEquals(mapOf(keyA to 3, keyB to 1), counts)
        assertEquals(store.seenDays(keyA), counts[keyA])
        assertEquals(emptyMap(), store.seenDaysOf(emptyList()))
    }

    @Test
    fun theGroupedReadHoldsMoreKeysThanOneStatementCanBind() = runTest {
        val many = (1..1_500).map { CellKey.global("lte", "001", "01", 1, it.toLong() + 1_000L) }
        store.upsertSighting(sighting(at(100), many.first()))
        store.upsertSighting(sighting(at(100), many.last()))

        val counts = store.seenDaysOf(many)

        assertEquals(mapOf(many.first() to 1, many.last() to 1), counts)
    }

    @Test
    fun theSameSightingWrittenTwiceCountsOnce() = runTest {
        store.upsertSighting(sighting(at(100)))
        store.upsertSighting(sighting(at(100)))
        assertEquals(1, store.seenDays(keyA))
    }

    @Test
    fun theDaysStayAfterTheSightingsAreDeleted() = runTest {
        store.upsertSighting(sighting(at(100)))
        store.upsertSighting(sighting(at(101)))
        store.upsertSighting(sighting(at(102)))
        db.openHelper.writableDatabase.execSQL("DELETE FROM cell_sightings")
        assertEquals(3, store.seenDays(keyA))
    }

    @Test
    fun aDayThatIsAlreadyThereKeepsItsFirstTime() = runTest {
        store.upsertSighting(sighting(at(100, 15)))
        store.upsertSighting(sighting(at(100, 9)))
        db.openHelper.readableDatabase.query("SELECT ts_ms FROM cell_days WHERE cell_key = '$keyA'").use {
            assertEquals(1, it.count)
        }
    }

    @Test
    fun theDaysOfABatchGroupByCellAndDayWithTheEarliestTime() {
        val rows = listOf(
            CellSightingRow(tsMs = at(100, 18), cellKey = keyA, role = "serving"),
            CellSightingRow(tsMs = at(100, 6), cellKey = keyA, role = "serving"),
            CellSightingRow(tsMs = at(101, 6), cellKey = keyA, role = "serving"),
            CellSightingRow(tsMs = at(100, 7), cellKey = keyB, role = "serving"),
            CellSightingRow(tsMs = at(100, 7), cellKey = " ", role = "serving"),
        )
        val days = CellDays.daysOf(rows, ZoneId.of("UTC"))
        assertEquals(3, days.size)
        assertEquals(at(100, 6), days.single { it.cellKey == keyA && it.day == 100L }.tsMs)
        assertEquals(at(100, 7), days.single { it.cellKey == keyB }.tsMs)
    }

    @Test
    fun theDayFollowsTheZone() {
        val ts = at(100, 22)
        assertEquals(100L, CellDays.epochDayOf(ts, ZoneId.of("UTC")))
        assertEquals(101L, CellDays.epochDayOf(ts, ZoneId.of("Asia/Kolkata")))
        assertEquals(0L, CellDays.epochDayOf(-5L, ZoneId.of("UTC")))
    }

    private companion object {
        const val HOUR_MS = 3_600_000L
        const val DAY_MS = 24 * HOUR_MS
    }
}
