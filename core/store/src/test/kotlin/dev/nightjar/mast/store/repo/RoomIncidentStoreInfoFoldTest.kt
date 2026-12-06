package dev.nightjar.mast.store.repo

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentCategory
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.db.NightJarDatabase
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The Info folds and the category counts of the Room incident store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomIncidentStoreInfoFoldTest {
    private lateinit var db: NightJarDatabase
    private lateinit var store: RoomIncidentStore
    private val zone = ZoneOffset.UTC
    private val dayMs = 24L * 60 * 60 * 1000
    private val today = FixedRepoClock.WALL_MS - FixedRepoClock.WALL_MS % dayMs
    private val everything = 0L to Long.MAX_VALUE

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        store = RoomIncidentStore(db, FixedRepoClock(), MapJournalStore())
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun info(
        type: IncidentType,
        startMs: Long,
        endMs: Long = startMs + 1_000,
        folded: Int = 1,
        sims: Set<SimSlot> = setOf(SimSlot(0)),
    ): Incident = incident(startEpochMs = startMs, endEpochMs = endMs, sims = sims, open = false, verdict = Verdict.INFO)
        .copy(type = type, foldCount = folded)

    private fun insertCount(day: String, kind: String, sims: String, count: Long, startMs: Long, endMs: Long) {
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO info_daily_counts (day, kind, sims, finding_count, start_ms, end_ms) VALUES (?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(day, kind, sims, count, startMs, endMs),
        )
    }

    @Test
    fun infoIncidentsOfOneDayTypeAndSimFoldIntoOneRow() = runTest {
        db.addSim(slot = 0)
        store.upsert(info(IncidentType.SIM_COMMAND, today + 1_000, folded = 3))
        store.upsert(info(IncidentType.SIM_COMMAND, today + 5_000, endMs = today + 9_000, folded = 2))
        store.upsert(info(IncidentType.FORWARDING_CHANGED, today + 2_000))

        val folds = store.infoFolds(everything.first, everything.second, zone)

        assertEquals(2, folds.size)
        val command = folds.single { it.type == IncidentType.SIM_COMMAND }
        assertEquals(5, command.count)
        assertEquals(today + 1_000, command.firstMs)
        assertEquals(today + 9_000, command.lastMs)
        assertEquals(LocalDate.ofEpochDay(today / dayMs), command.day)
        assertEquals(2, command.incidentIds.size)
        assertEquals(IncidentCategory.SIM_AND_CALLS, command.category)
    }

    @Test
    fun aDailyCountOfAgedOutIncidentsJoinsTheLiveFold() = runTest {
        db.addSim(slot = 0)
        val day = LocalDate.ofEpochDay(today / dayMs).toString()
        insertCount(day, "sim_command", "0", count = 10, startMs = today + 100, endMs = today + 200)
        store.upsert(info(IncidentType.SIM_COMMAND, today + 1_000, folded = 3))

        val fold = store.infoFolds(0L, Long.MAX_VALUE, zone).single()

        assertEquals(13, fold.count)
        assertEquals(today + 100, fold.firstMs)
        assertEquals(1, fold.incidentIds.size)
    }

    @Test
    fun aDailyCountAloneGivesAFoldWithNoDetail() = runTest {
        val old = today - 100 * dayMs
        insertCount(LocalDate.ofEpochDay(old / dayMs).toString(), "locked_out", "", count = 7, startMs = old, endMs = old + 10)

        val fold = store.infoFolds(0L, Long.MAX_VALUE, zone).single()

        assertEquals(IncidentType.LOCKED_OUT, fold.type)
        assertEquals(setOf(SimSlot.DEVICE), fold.sims)
        assertEquals(7, fold.count)
        assertTrue(!fold.hasDetail)
    }

    @Test
    fun theRangeSelectsDailyCountsByDay() = runTest {
        val inRange = today - 10 * dayMs
        val outside = today - 100 * dayMs
        insertCount(LocalDate.ofEpochDay(inRange / dayMs).toString(), "sim_command", "0", 1, inRange, inRange)
        insertCount(LocalDate.ofEpochDay(outside / dayMs).toString(), "sim_command", "0", 1, outside, outside)

        val folds = store.infoFolds(today - 30 * dayMs, today, zone)

        assertEquals(1, folds.size)
        assertEquals(LocalDate.ofEpochDay(inRange / dayMs), folds.single().day)
    }

    @Test
    fun damagedDailyCountRowsAreLeftOut() = runTest {
        val day = LocalDate.ofEpochDay(today / dayMs).toString()
        insertCount("2023-13-45", "sim_command", "0", 1, today, today)
        insertCount(day, "type_from_a_newer_app", "0", 1, today, today)
        insertCount(day, "sim_command", "a,b", 1, today, today)
        insertCount(day, "sim_command", "-2", 1, today, today)
        insertCount(day, "sim_command", "1", 0, today, today)
        insertCount(day, "locked_out", "1", 4, today, today)

        val folds = store.infoFolds(0L, Long.MAX_VALUE, zone)

        assertEquals(listOf(IncidentType.LOCKED_OUT), folds.map { it.type })
    }

    @Test
    fun alertIncidentsAreNotInfoFolds() = runTest {
        db.addSim(slot = 0)
        store.upsert(info(IncidentType.SIM_COMMAND, today + 1_000, folded = 1))
        store.upsert(
            incident(startEpochMs = today + 2_000, endEpochMs = today + 3_000, open = false, verdict = Verdict.WORTH_A_LOOK)
                .copy(type = IncidentType.SIM_COMMAND),
        )

        val folds = store.infoFolds(0L, Long.MAX_VALUE, zone)

        assertEquals(1, folds.size)
        assertEquals(1, folds.single().count)
    }

    @Test
    fun anEmptyOrReversedRangeGivesNothing() = runTest {
        db.addSim(slot = 0)
        store.upsert(info(IncidentType.SIM_COMMAND, today + 1_000))

        assertEquals(emptyList(), store.infoFolds(10L, 5L, zone))
        assertEquals(0, store.categoryCounts(10L, 5L, zone).total)
    }

    @Test
    fun categoryCountsSeparateAlertsFromFoldedInfoRows() = runTest {
        db.addSim(slot = 0)
        store.upsert(
            incident(startEpochMs = today + 1_000, endEpochMs = today + 2_000, open = false, verdict = Verdict.LIKELY_ATTACK)
                .copy(type = IncidentType.ENCRYPTION_OFF),
        )
        store.upsert(info(IncidentType.SIM_COMMAND, today + 3_000, folded = 4))
        store.upsert(info(IncidentType.SIM_COMMAND, today + 4_000, folded = 2))
        store.upsert(info(IncidentType.NETWORK_DOWNGRADED, today + 5_000))
        insertCount(LocalDate.ofEpochDay((today - 20 * dayMs) / dayMs).toString(), "locked_out", "0", 9, today - 20 * dayMs, today - 20 * dayMs)

        val counts = store.categoryCounts(0L, Long.MAX_VALUE, zone)

        assertEquals(1, counts.alertRows.getValue(IncidentCategory.ENCRYPTION))
        assertEquals(1, counts.alerts)
        assertEquals(1, counts.infoRows.getValue(IncidentCategory.SIM_AND_CALLS))
        // Two Network folds: the downgrade of today and the lockout of 20 days ago.
        assertEquals(2, counts.infoRows.getValue(IncidentCategory.NETWORK))
        assertEquals(1 + 1 + 2, counts.total)
        assertEquals(0, counts.rows(IncidentCategory.PHONE))
    }
}
