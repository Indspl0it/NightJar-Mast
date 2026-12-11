package dev.nightjar.mast.store.rules

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.store.api.RetentionRule
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.db.SchemaRetention
import dev.nightjar.mast.store.db.TableRetention
import dev.nightjar.mast.store.retention.FakeRetentionClock
import dev.nightjar.mast.store.retention.RetentionExecutor
import dev.nightjar.mast.store.retention.RetentionFixture
import dev.nightjar.mast.store.retention.RetentionFixture.Companion.DAY
import dev.nightjar.mast.store.retention.RetentionFixture.Companion.NOW
import dev.nightjar.mast.store.retention.RetentionHolds
import dev.nightjar.mast.store.retention.RetentionOutcome
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreRetentionRulesTest {

    private lateinit var room: NightJarDatabase
    private lateinit var db: SupportSQLiteDatabase
    private lateinit var fx: RetentionFixture
    private lateinit var slicesDir: File
    private val clock = FakeRetentionClock(NOW)
    private var nextRef = 0L

    @Before
    fun setUp() {
        room = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        db = room.openHelper.writableDatabase
        fx = RetentionFixture(db)
        slicesDir = Files.createTempDirectory("slices").toFile()
    }

    @After
    fun tearDown() {
        room.close()
        slicesDir.listFiles()?.forEach { it.delete() }
        slicesDir.delete()
    }

    private fun TestScope.executor() = RetentionExecutor(
        database = { db },
        slicesDir = slicesDir,
        clock = clock,
        holds = RetentionHolds(),
        budget = null,
        dispatcher = UnconfinedTestDispatcher(testScheduler),
    )

    private fun lastRowId(): Long = db.query("SELECT last_insert_rowid()").use { c ->
        c.moveToFirst()
        c.getLong(0)
    }

    private fun exists(table: String, rowId: Long): Boolean = fx.count(table, "rowid = $rowId") == 1L

    /**
     * Writes one synthetic row of [table] with the time [tsMs] in its rule's time column and
     * returns its row ID.
     */
    private fun insert(table: String, tsMs: Long): Long {
        val ref = nextRef++
        when (table) {
            "events" -> return fx.event(tsMs)
            "raw_frames" -> db.execSQL(
                "INSERT INTO raw_frames (boot_id, raw_ref, ts_ms, codec) VALUES ('b1', ?, ?, 'hdlc')",
                arrayOf<Any?>(ref, tsMs),
            )
            "cells" -> fx.cell("lte:001-01:1:$ref", tsMs)
            "cell_sightings" -> db.execSQL(
                "INSERT INTO cell_sightings (ts_ms, cell_key, role) VALUES (?, ?, 'serving')",
                arrayOf<Any?>(tsMs, "lte:001-01:1:$ref"),
            )
            "cell_days" -> db.execSQL(
                "INSERT INTO cell_days (cell_key, day, ts_ms) VALUES (?, ?, ?)",
                arrayOf<Any?>("lte:001-01:1:$ref", ref, tsMs),
            )
            "towers" -> return fx.tower(mcc = 1, mnc = 1, area = 1, cid = ref, lastSeenMs = tsMs)
            "notifications" -> db.execSQL(
                "INSERT INTO notifications (ts_ms, kind) VALUES (?, 'alert')",
                arrayOf<Any?>(tsMs),
            )
            "replay_runs" -> db.execSQL(
                "INSERT INTO replay_runs (created_ms, source, analyzers, state) VALUES (?, 'corpus', '[]', 'done')",
                arrayOf<Any?>(tsMs),
            )
            "research_audit" -> db.execSQL(
                "INSERT INTO research_audit (ts_ms, tool, action, is_write) VALUES (?, 'efs_browser', 'read', 0)",
                arrayOf<Any?>(tsMs),
            )
            "arrival_entries" -> db.execSQL(
                "INSERT INTO arrival_entries (ts_ms, sim_id, mcc, place_name, reason, off_minutes) " +
                    "VALUES (?, 0, '404', NULL, 'new_country', 90)",
                arrayOf<Any?>(tsMs),
            )
            "downloads" -> db.execSQL(
                "INSERT INTO downloads (ts_ms, job_id, purpose, host, path, method, bytes_in, bytes_out) " +
                    "VALUES (?, 'j', 'tiles', 'example.org', '/t', 'GET', 0, 0)",
                arrayOf<Any?>(tsMs),
            )
            "info_daily_counts" -> db.execSQL(
                "INSERT INTO info_daily_counts (day, kind, sims, finding_count, start_ms, end_ms) " +
                    "VALUES (?, 'sim_command', '0', 1, ?, ?)",
                arrayOf<Any?>("day-$ref", tsMs, tsMs),
            )
            else -> error("No insert for table $table")
        }
        return lastRowId()
    }

    private fun rule(table: String): RetentionRule =
        assertNotNull(StoreRetentionRules.ruleFor(table), "No rule for $table")

    /**
     * For [table]: a row older than the window inside a pin stays, a row older than the window
     * outside every pin goes, and a row inside the window stays.
     */
    private fun pinnedRowsSurvive(table: String) = runTest {
        val r = rule(table)
        val windowMs = r.window.inWholeMilliseconds
        val pinnedTs = NOW - windowMs - 10 * DAY
        val oldTs = NOW - windowMs - 40 * DAY
        val pinned = insert(table, pinnedTs)
        val old = insert(table, oldTs)
        val young = insert(table, NOW - DAY)
        fx.pin(fromMs = pinnedTs - DAY, toMs = pinnedTs + DAY)

        val report = executor().run(listOf(r))

        assertEquals(RetentionOutcome.COMPLETED, report.outcome, "outcome for $table")
        val result = report.rules.single { it.table == table }
        assertNull(result.skipped, "the rule for $table must run")
        assertEquals(1L, result.deletedByAge, "deleted rows of $table")
        assertTrue(exists(table, pinned), "the pinned row of $table must survive")
        assertFalse(exists(table, old), "the unpinned old row of $table must go")
        assertTrue(exists(table, young), "the young row of $table must stay")
    }

    @Test
    fun eventsKeepPinnedRows() = pinnedRowsSurvive("events")

    @Test
    fun rawFramesKeepPinnedRows() = pinnedRowsSurvive("raw_frames")

    @Test
    fun cellsKeepPinnedRows() = pinnedRowsSurvive("cells")

    @Test
    fun cellSightingsKeepPinnedRows() = pinnedRowsSurvive("cell_sightings")

    @Test
    fun cellDaysKeepPinnedRows() = pinnedRowsSurvive("cell_days")

    @Test
    fun ownTowersKeepPinnedRows() = pinnedRowsSurvive("towers")

    @Test
    fun notificationsKeepPinnedRows() = pinnedRowsSurvive("notifications")

    @Test
    fun replayRunsKeepPinnedRows() = pinnedRowsSurvive("replay_runs")

    @Test
    fun researchAuditKeepsPinnedRows() = pinnedRowsSurvive("research_audit")

    @Test
    fun arrivalEntriesKeepPinnedRows() = pinnedRowsSurvive("arrival_entries")

    @Test
    fun downloadsKeepPinnedRows() = pinnedRowsSurvive("downloads")

    @Test
    fun infoDailyCountsKeepPinnedRows() = pinnedRowsSurvive("info_daily_counts")

    @Test
    fun eventsPinnedToAnIncidentSurviveOutsideEveryPinRange() = runTest {
        val incident = fx.incident(openedMs = NOW - 50 * DAY)
        val pinnedEvent = fx.event(NOW - 30 * DAY)
        val loose = fx.event(NOW - 30 * DAY)
        fx.pinEvent(incident, pinnedEvent)

        executor().run(listOf(rule("events")))

        assertTrue(fx.exists("events", pinnedEvent))
        assertFalse(fx.exists("events", loose))
    }

    @Test
    fun towersFromADataPackHaveNoOwnTimeAndAreNeverAged() = runTest {
        db.execSQL(
            "INSERT INTO towers (source, radio, mcc, mnc, area, cid) VALUES ('ocid_mirror', 'lte', 1, 1, 1, 900)",
        )
        val packRow = lastRowId()
        val ownOld = fx.tower(mcc = 1, mnc = 1, area = 1, cid = 901, lastSeenMs = NOW - 200 * DAY)
        // A fresh row: without recent data the clock guard treats the wall clock as far ahead and ages nothing.
        fx.tower(mcc = 1, mnc = 1, area = 1, cid = 902, lastSeenMs = NOW)

        executor().run(listOf(rule("towers")))

        assertTrue(exists("towers", packRow))
        assertFalse(exists("towers", ownOld))
    }

    @Test
    fun cellsThatAnIncidentNamesSurviveAtAnyAge() = runTest {
        val incident = fx.incident(openedMs = NOW - 300 * DAY)
        fx.cell("lte:001-01:1:77", NOW - 200 * DAY)
        fx.incidentCell(incident, "lte:001-01:1:77")
        fx.cell("lte:001-01:1:78", NOW - 200 * DAY)
        // A fresh row: without recent data the clock guard treats the wall clock as far ahead and ages nothing.
        fx.cell("lte:001-01:1:79", NOW)

        executor().run(listOf(rule("cells")))

        assertEquals(1L, fx.count("cells", "cell_key = 'lte:001-01:1:77'"))
        assertEquals(0L, fx.count("cells", "cell_key = 'lte:001-01:1:78'"))
    }

    @Test
    fun everyTableHasOnePinAwareRuleWithTheSchemaWindow() {
        val rules = StoreRetentionRules.rules
        assertEquals(StoreRetentionRules.TABLES.size, rules.size)
        assertEquals(StoreRetentionRules.TABLES, rules.map { it.table })
        for (r in rules) {
            val schema = assertIs<TableRetention.Window>(SchemaRetention.byTable[r.table], r.table)
            assertEquals(schema.timeColumn, r.timeColumn, r.table)
            assertEquals(schema.days.days, r.window, r.table)
            assertTrue(r.pinAware, "${r.table} must be pin-aware")
            assertNull(r.capBytes, r.table)
        }
    }

    @Test
    fun theExpectedWindows() {
        val days = StoreRetentionRules.rules.associate { it.table to it.window.inWholeDays }
        assertEquals(7L, days["raw_frames"])
        for (table in listOf("cells", "cell_sightings", "towers", "notifications", "replay_runs", "research_audit", "arrival_entries", "downloads")) {
            assertEquals(90L, days[table], table)
        }
        // The daily counts of Info incidents stay 1 year, by the time of their last finding.
        assertEquals(365L, days["info_daily_counts"])
        assertEquals("end_ms", StoreRetentionRules.ruleFor("info_daily_counts")?.timeColumn)
        // The calendar days of a cell stay 1 year, so a known tower stays known.
        assertEquals(365L, days["cell_days"])
        assertEquals("ts_ms", StoreRetentionRules.ruleFor("cell_days")?.timeColumn)
    }

    @Test
    fun theStoreGivesNoEventsRuleSoTheKeepHistoryChoiceDecides() {
        // The recorder rules give events the Keep history window. A store rule as well would make
        // the shortest window win, so a choice longer than 7 days would never apply.
        assertFalse("events" in StoreRetentionRules.TABLES)
        assertTrue(StoreRetentionRules.rules.none { it.table == "events" })
    }

    @Test
    fun tablesThatTheSchemaDoesNotAgeGetNoRule() {
        assertNull(StoreRetentionRules.ruleFor("journal"))
        assertNull(StoreRetentionRules.ruleFor("raw_slices"))
        assertNull(StoreRetentionRules.ruleFor("no_such_table"))
    }

    @Test
    fun theModuleContributesTheRules() {
        assertEquals(StoreRetentionRules.rules, StoreRetentionRulesModule.storeRetentionRules())
    }
}
