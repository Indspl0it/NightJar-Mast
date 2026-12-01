package dev.nightjar.mast.quality.tests.storage

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nightjar.mast.quality.tests.QualityLog
import dev.nightjar.mast.quality.tests.storage.LoadWriter.Companion.DAY_MS
import dev.nightjar.mast.quality.tests.storage.LoadWriter.Companion.HOUR_MS
import dev.nightjar.mast.quality.tests.storage.LoadWriter.Companion.PIN_MARGIN_MS
import dev.nightjar.mast.recorder.budget.RecorderCategory
import dev.nightjar.mast.store.retention.RetentionExecutor
import dev.nightjar.mast.store.retention.RetentionHolds
import dev.nightjar.mast.store.retention.RetentionOutcome
import dev.nightjar.mast.store.retention.RetentionReport
import dev.nightjar.mast.store.retention.StorageBudget
import dev.nightjar.mast.store.retention.TotalCap
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A clock-accelerated storage load through the real encrypted store and the real retention
 * executor, with the recorder's default retention rules (7 days raw, 90 days rollups, events cap
 * 300 MB).
 *
 * The load runs in the test process on its own database file (never the app's database) with a
 * test key (never a Keystore alias). A simulated hour takes well under a second.
 *
 * What it checks:
 * - Budget: over 8 simulated days the events table stays at or below its cap at each hourly
 *   sample, and the database file plus the slice folder stay at or below the 5 GB total cap.
 * - Day 8: after the daily retention run, no unpinned event older than 7 days is left, no rollup
 *   older than 90 days is left, rollups between 7 and 90 days stay, and every event in an incident
 *   window pin or pinned as evidence stays.
 * - Overload: at a write rate far above the reference, each daily run trims the events table to
 *   its cap.
 *
 * Load model and gaps:
 * - The events table holds normalized events, not the raw DIAG frames (530 frames/s at the
 *   reference rate go to the bridge ring and the analyzers, not to the table). The test writes
 *   30 MB of event payload per day, a rate above a busy reference day, so 8 days fill most of
 *   the cap.
 * - The signal tables (1 Hz cell samples) are not written. Their cap goes through the same rule
 *   path as the events cap.
 * - The bridge ring (64 MB) lives in the bridge process. This test does not see it.
 * - The app binds no incident pin store, so in the app the incident pinner writes no pin rows. The
 *   test writes the pin row that the pinner would write (10 minutes around the incident).
 * - The app runs retention once a day. Between two runs the events table can grow past its cap
 *   by up to one day of writes. The overload test logs that peak and does not fail on it.
 */
@RunWith(AndroidJUnit4::class)
class StorageLoadTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = JournalTestDatabase(context, DB_NAME)
    private val slicesDir = File(context.filesDir, SLICES_DIR)
    private lateinit var db: SupportSQLiteDatabase

    @Before
    fun open() {
        database.removeFiles()
        removeSlices()
        slicesDir.mkdirs()
        db = database.open().openHelper.writableDatabase
    }

    @After
    fun close() {
        database.removeFiles()
        removeSlices()
    }

    @Test
    fun anEightDayLoadStaysInBudgetAndDayEightRetentionKeepsThePins() = runBlocking<Unit> {
        val clock = LoadClock(T0)
        val writer = LoadWriter(db).also { it.sims() }
        val executor = executor(clock)
        val rules = defaultRecorderRules()
        val eventsCap = RecorderCategory.EVENTS.capBytes

        // Rollups from 100 days before the start, so day 8 has rollups past the 90-day window.
        writer.hourlyRollups(T0 - ROLLUP_HISTORY_DAYS * DAY_MS, T0)

        val rowsPerHour = rowsPerHour(BUDGET_MB_PER_DAY)
        var incidentAt = 0L
        var windowEvents = 0L
        var evidence = emptyList<Long>()
        var peak = 0L
        var lastReport: RetentionReport? = null
        for (hour in 0 until LOAD_DAYS * HOURS_PER_DAY) {
            val from = clock.wallMs()
            val first = writer.events(from, HOUR_MS, rowsPerHour)
            writer.hourlyRollups(from, from + HOUR_MS)
            if (hour == INCIDENT_HOUR) {
                // A closed incident in the middle of this hour, with five evidence events from the hour before.
                incidentAt = from + HOUR_MS / 2
                evidence = (0 until EVIDENCE_EVENTS).map { first - rowsPerHour + it }
                writer.closedIncidentWithPin(incidentAt, evidence)
                windowEvents = inPin(incidentAt)
                assertTrue("The incident window holds no events.", windowEvents > 0)
            }
            clock.advance(HOUR_MS)
            if ((hour + 1) % HOURS_PER_DAY == 0) {
                lastReport = executor.run(rules)
                assertEquals("Retention after day ${(hour + 1) / HOURS_PER_DAY}", RetentionOutcome.COMPLETED, lastReport.outcome)
            }
            val events = tableBytes(db, EVENTS)
            peak = maxOf(peak, events)
            assertTrue("Hour $hour: events use $events bytes, the cap is $eventsCap.", events <= eventsCap)
        }

        val now = clock.wallMs()
        val total = usedBytes()
        QualityLog.i(TAG, "Budget load: events peak $peak bytes, total $total bytes, last run $lastReport")
        assertTrue("App data uses $total bytes, the total cap is ${TotalCap().capBytes}.", total <= TotalCap().capBytes)

        val rawCutoff = now - DEFAULT_RAW_DAYS * DAY_MS
        val rollupCutoff = now - DEFAULT_ROLLUP_DAYS * DAY_MS
        assertEquals(
            "Unpinned events older than 7 days are left after the day 8 run.",
            0L,
            longQuery(
                db,
                "SELECT COUNT(*) FROM events e WHERE e.ts_ms < ? " +
                    "AND NOT EXISTS (SELECT 1 FROM pins p WHERE e.ts_ms BETWEEN p.from_ms AND p.to_ms) " +
                    "AND NOT EXISTS (SELECT 1 FROM pinned_events pe WHERE pe.event_id = e.id)",
                rawCutoff,
            ),
        )
        assertTrue("No event of the last 7 days is left.", longQuery(db, "SELECT COUNT(*) FROM events WHERE ts_ms >= ?", rawCutoff) > 0)
        assertEquals(
            "Rollups older than 90 days are left.",
            0L,
            longQuery(db, "SELECT COUNT(*) FROM modem_rate_rollups WHERE minute_ms < ?", rollupCutoff),
        )
        assertTrue(
            "Rollups between 7 and 90 days old were deleted.",
            longQuery(db, "SELECT COUNT(*) FROM modem_rate_rollups WHERE minute_ms >= ? AND minute_ms < ?", rollupCutoff, rawCutoff) > 0,
        )
        assertTrue("The incident is not older than 7 days, so the pin proves nothing.", incidentAt + PIN_MARGIN_MS < rawCutoff)
        assertEquals("Events in the incident window pin were deleted.", windowEvents, inPin(incidentAt))
        evidence.forEach { id ->
            assertEquals("Evidence event $id was deleted.", 1L, longQuery(db, "SELECT COUNT(*) FROM events WHERE id = ?", id))
        }
    }

    @Test
    fun anOverloadIsTrimmedToTheEventsCapAtEachDailyRun() = runBlocking<Unit> {
        val clock = LoadClock(T0)
        val writer = LoadWriter(db).also { it.sims() }
        val executor = executor(clock)
        val rules = defaultRecorderRules()
        val eventsCap = RecorderCategory.EVENTS.capBytes
        val rowsPerHour = rowsPerHour(OVERLOAD_MB_PER_DAY)
        var peakBetweenRuns = 0L
        var trimmedByCap = 0L
        for (hour in 0 until OVERLOAD_DAYS * HOURS_PER_DAY) {
            writer.events(clock.wallMs(), HOUR_MS, rowsPerHour)
            clock.advance(HOUR_MS)
            if ((hour + 1) % HOURS_PER_DAY == 0) {
                peakBetweenRuns = maxOf(peakBetweenRuns, tableBytes(db, EVENTS))
                val report = executor.run(rules)
                assertEquals(RetentionOutcome.COMPLETED, report.outcome)
                trimmedByCap += report.rules.filter { it.table == EVENTS }.sumOf { it.deletedByCap }
                val events = tableBytes(db, EVENTS)
                assertTrue("Day ${(hour + 1) / HOURS_PER_DAY}: events use $events bytes after the run, the cap is $eventsCap.", events <= eventsCap)
            }
        }
        QualityLog.i(TAG, "Overload: peak between daily runs $peakBetweenRuns bytes, $trimmedByCap rows trimmed by the cap")
        assertTrue("The overload never reached the cap, so the trim was not tested.", trimmedByCap > 0)
    }

    private fun executor(clock: LoadClock) = RetentionExecutor(
        database = { db },
        slicesDir = slicesDir,
        clock = clock,
        holds = RetentionHolds(),
        budget = object : StorageBudget {
            override suspend fun usedBytes(): Long = this@StorageLoadTest.usedBytes()
        },
        dispatcher = Dispatchers.IO,
    )

    /** Events inside the pin window around [atMs]. */
    private fun inPin(atMs: Long): Long =
        longQuery(db, "SELECT COUNT(*) FROM events WHERE ts_ms BETWEEN ? AND ?", atMs - PIN_MARGIN_MS, atMs + PIN_MARGIN_MS)

    /** The bytes of the test database files and the slice folder: the app data that the load fills. */
    private fun usedBytes(): Long {
        val dbDir = context.getDatabasePath(DB_NAME).parentFile
        val dbFiles = dbDir?.listFiles().orEmpty().filter { it.isFile && it.name.startsWith(DB_NAME) }.sumOf { it.length() }
        val slices = slicesDir.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() }
        return dbFiles + slices
    }

    private fun removeSlices() {
        slicesDir.listFiles().orEmpty().filter { it.isFile }.forEach { it.delete() }
        slicesDir.delete()
    }

    private companion object {
        const val TAG = "NjStorageLoad"
        const val DB_NAME = "quality-storage-load.db"
        const val SLICES_DIR = "quality-storage-load-slices"
        const val EVENTS = "events"

        /** 2026-01-01 00:00 UTC: a fixed synthetic start. */
        const val T0 = 1_767_225_600_000L
        const val LOAD_DAYS = 8
        const val OVERLOAD_DAYS = 3
        const val HOURS_PER_DAY = 24
        const val ROLLUP_HISTORY_DAYS = 100L
        // About 34 MB a day with the other columns: 8 days stay under the cap even before the day 8 run.
        const val BUDGET_MB_PER_DAY = 30L
        const val OVERLOAD_MB_PER_DAY = 160L
        const val INCIDENT_HOUR = 6
        const val EVIDENCE_EVENTS = 5
        const val BYTES_PER_MB = 1_000_000L

        /** Rows per simulated hour for [mbPerDay] megabytes of events per day, by payload size. */
        fun rowsPerHour(mbPerDay: Long): Int = (mbPerDay * BYTES_PER_MB / HOURS_PER_DAY / LoadWriter.PAYLOAD_BYTES).toInt()
    }
}
