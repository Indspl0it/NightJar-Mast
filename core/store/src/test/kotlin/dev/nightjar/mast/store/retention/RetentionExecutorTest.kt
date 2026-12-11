package dev.nightjar.mast.store.retention

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.store.api.IncidentState
import dev.nightjar.mast.store.api.RetentionRule
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.retention.RetentionFixture.Companion.DAY
import dev.nightjar.mast.store.retention.RetentionFixture.Companion.NOW
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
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
class RetentionExecutorTest {

    private lateinit var room: NightJarDatabase
    private lateinit var db: SupportSQLiteDatabase
    private lateinit var fx: RetentionFixture
    private lateinit var slicesDir: File
    private val clock = FakeRetentionClock(NOW)
    private val holds = RetentionHolds()

    private val events7 = RetentionRule("events", "ts_ms", 7.days, pinAware = true)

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

    private fun TestScope.executor(
        budget: StorageBudget? = null,
        totalCap: TotalCap = TotalCap(),
        batchRows: Int = RetentionExecutor.MAX_BATCH_ROWS,
        maxPendingFiles: Int = RetentionExecutor.MAX_PENDING_FILES,
        zone: java.time.ZoneId = java.time.ZoneOffset.UTC,
    ) = RetentionExecutor(
        database = { db },
        slicesDir = slicesDir,
        clock = clock,
        holds = holds,
        budget = budget,
        dispatcher = UnconfinedTestDispatcher(testScheduler),
        totalCap = totalCap,
        batchRows = batchRows,
        maxPendingFiles = maxPendingFiles,
        zone = { zone },
    )

    private fun budget(used: suspend () -> Long?): StorageBudget = object : StorageBudget {
        override suspend fun usedBytes(): Long? = used()
    }

    private fun file(name: String): File = File(slicesDir, name).also { it.writeBytes(ByteArray(4)) }

    // ---- Age ---------------------------------------------------------------------------------

    @Test
    fun rowsOlderThanTheWindowAreDeletedAndNewerRowsStay() = runTest {
        val old = fx.event(NOW - 8 * DAY)
        val young = fx.event(NOW - 6 * DAY)

        val report = executor().run(listOf(events7))

        assertEquals(RetentionOutcome.COMPLETED, report.outcome)
        assertFalse(fx.exists("events", old))
        assertTrue(fx.exists("events", young))
        assertEquals(1, report.rules.single().deletedByAge)
        assertEquals(1, report.deletedRows)
        assertTrue(report.freedBytes > 0)
    }

    @Test
    fun manyBatchesDeleteEveryOldRow() = runTest {
        repeat(10) { fx.event(NOW - 10 * DAY - it) }
        val report = executor(batchRows = 3).run(listOf(events7))
        assertEquals(10, report.rules.single().deletedByAge)
        assertEquals(0, fx.count("events"))
    }

    @Test
    fun batchSizeAboveTheLimitIsRefused() = runTest {
        assertFailsWith<IllegalArgumentException> { executor(batchRows = RetentionExecutor.MAX_BATCH_ROWS + 1) }
        assertFailsWith<IllegalArgumentException> { executor(batchRows = 0) }
    }

    @Test
    fun rowExactlyAtTheCutoffStays() = runTest {
        val atCutoff = fx.event(NOW - 7 * DAY)
        executor().run(listOf(events7))
        assertTrue(fx.exists("events", atCutoff))
    }

    @Test
    fun changedWindowAppliesAtTheNextRun() = runTest {
        val event = fx.event(NOW - 10 * DAY)
        val executor = executor()
        executor.run(listOf(RetentionRule("events", "ts_ms", 30.days, pinAware = true)))
        assertTrue(fx.exists("events", event))
        executor.run(listOf(events7))
        assertFalse(fx.exists("events", event))
    }

    // ---- Protections -------------------------------------------------------------------------

    @Test
    fun rowsInsideAPinStay() = runTest {
        val pinned = fx.event(NOW - 20 * DAY)
        val free = fx.event(NOW - 30 * DAY)
        fx.pin(NOW - 21 * DAY, NOW - 19 * DAY)

        executor().run(listOf(events7))

        assertTrue(fx.exists("events", pinned))
        assertFalse(fx.exists("events", free))
    }

    @Test
    fun pinForOneSimKeepsThatSimAndRowsWithoutSim() = runTest {
        fx.sim(1)
        fx.sim(2)
        val ts = NOW - 20 * DAY
        val simOne = fx.event(ts, simId = 1)
        val simTwo = fx.event(ts, simId = 2)
        val noSim = fx.event(ts, simId = null)
        fx.pin(ts - 1, ts + 1, simId = 1)

        executor().run(listOf(events7))

        assertTrue(fx.exists("events", simOne))
        assertFalse(fx.exists("events", simTwo))
        assertTrue(fx.exists("events", noSim))
    }

    @Test
    fun ruleThatIsNotPinAwareStillKeepsPinsBecauseTheSchemaIs() = runTest {
        val pinned = fx.event(NOW - 20 * DAY)
        fx.pin(NOW - 21 * DAY, NOW - 19 * DAY)
        executor().run(listOf(RetentionRule("events", "ts_ms", 7.days, pinAware = false)))
        assertTrue(fx.exists("events", pinned))
    }

    @Test
    fun eventPinnedToAnIncidentStays() = runTest {
        val incident = fx.incident(NOW - 50 * DAY)
        val event = fx.event(NOW - 40 * DAY)
        fx.pinEvent(incident, event)
        executor().run(listOf(events7))
        assertTrue(fx.exists("events", event))
    }

    @Test
    fun rowsAfterTheStartOfAnOpenIncidentStay() = runTest {
        fx.incident(NOW - 10 * DAY, state = IncidentState.OPEN)
        val before = fx.event(NOW - 12 * DAY)
        val after = fx.event(NOW - 9 * DAY)

        executor().run(listOf(events7))

        assertFalse(fx.exists("events", before))
        assertTrue(fx.exists("events", after))
    }

    @Test
    fun anIncidentThatStaysOpenKeepsOnlyItsContextWindowAndItsLinks() = runTest {
        val open = fx.incident(NOW - 60 * DAY, state = IncidentState.OPEN)
        val inWindow = fx.event(NOW - 58 * DAY)
        val late = fx.event(NOW - 20 * DAY)
        val evidence = fx.event(NOW - 25 * DAY)
        fx.evidence(fx.finding(open, NOW - 25 * DAY), evidence)

        executor().run(listOf(events7))

        assertTrue(fx.exists("events", inWindow))
        assertFalse(fx.exists("events", late))
        assertTrue(fx.exists("events", evidence))
    }

    /** An incident that stayed at info level; [reviewedMs] is set when the user opened it. */
    private fun infoIncident(
        lastMs: Long,
        reviewedMs: Long? = null,
        userVerdict: String? = null,
        verdictMax: Int = 0,
        state: String = IncidentState.CLOSED,
        kind: String = "sim_command",
        openedMs: Long = lastMs,
        foldCount: Int = 1,
    ): Long {
        val closedMs = if (state == IncidentState.OPEN) null else lastMs
        db.execSQL(
            "INSERT INTO incidents (kind, verdict, verdict_max, verdict_pre_gate, state, signature_hash, opened_ms, " +
                "last_ms, closed_ms, fold_count, reviewed_ms, user_verdict, rule_version) " +
                "VALUES (?, 0, ?, 0, ?, 'sig', ?, ?, ?, ?, ?, ?, '1')",
            arrayOf<Any?>(kind, verdictMax, state, openedMs, lastMs, closedMs, foldCount, reviewedMs, userVerdict),
        )
        return db.query("SELECT last_insert_rowid()").use { c -> c.moveToFirst(); c.getLong(0) }
    }

    /** Links [incidentId] to a SIM row of [slot] (the SIM row is made when it is missing). */
    private fun linkSim(incidentId: Long, slot: Int) {
        db.execSQL(
            "INSERT OR IGNORE INTO sims (id, iccid_hash, slot, chip_color, first_seen_ms, last_seen_ms, active) " +
                "VALUES (?, ?, ?, 'sim_a', 0, 0, 1)",
            arrayOf<Any?>(100L + slot, "hash-$slot", slot),
        )
        db.execSQL("INSERT INTO incident_sims (incident_id, sim_id) VALUES (?, ?)", arrayOf<Any?>(incidentId, 100L + slot))
    }

    private data class DailyCount(val kind: String, val sims: String, val findings: Long, val startMs: Long, val endMs: Long)

    private fun dailyCounts(day: String): List<DailyCount> =
        db.query(
            "SELECT kind, sims, finding_count, start_ms, end_ms FROM info_daily_counts WHERE day = ? ORDER BY kind, sims",
            arrayOf<Any?>(day),
        ).use { c ->
            val out = ArrayList<DailyCount>()
            while (c.moveToNext()) out += DailyCount(c.getString(0), c.getString(1), c.getLong(2), c.getLong(3), c.getLong(4))
            out
        }

    @Test
    fun anInfoIncidentThatNobodyOpenedIsDeletedAfterSevenDaysWithItsFindings() = runTest {
        val quiet = infoIncident(NOW - 10 * DAY)
        val finding = fx.finding(quiet, NOW - 10 * DAY)
        val recent = infoIncident(NOW - 5 * DAY)
        val opened = infoIncident(NOW - 10 * DAY, reviewedMs = NOW - 9 * DAY)
        val judged = infoIncident(NOW - 10 * DAY, userVerdict = "useful")
        val raised = infoIncident(NOW - 10 * DAY, verdictMax = 1)
        val pinned = infoIncident(NOW - 10 * DAY)
        fx.pinEvent(pinned, fx.event(NOW - 10 * DAY))
        // A fresh row: without recent data the clock guard treats the wall clock as far ahead.
        fx.event(NOW)

        val report = executor().run(listOf(events7))

        assertEquals(0, fx.count("incidents", "id = $quiet"))
        assertEquals(0, fx.count("findings", "id = $finding"))
        for (kept in listOf(recent, opened, judged, raised, pinned)) {
            assertEquals(1, fx.count("incidents", "id = $kept"), "incident $kept")
        }
        assertEquals(1, report.rules.single { it.table == "incidents" }.deletedByAge)
    }

    @Test
    fun anInfoIncidentThatAgedOutJoinsTheDailyCountOfItsDayTypeAndSimSet() = runTest {
        val day = DAY * 900 // a whole UTC day: 1972-06-19
        val a = infoIncident(lastMs = day + 5_000, openedMs = day + 1_000, foldCount = 3)
        val b = infoIncident(lastMs = day + 9_000, openedMs = day + 2_000, foldCount = 2)
        val otherType = infoIncident(lastMs = day + 4_000, openedMs = day + 3_000, kind = "forwarding_changed")
        val simOne = infoIncident(lastMs = day + 6_000, openedMs = day + 4_000)
        val nextDay = infoIncident(lastMs = day + DAY + 100, openedMs = day + DAY + 50)
        linkSim(simOne, slot = 1)
        // Two links of the same SIM set count once, and the slot order does not matter.
        val twoSims = infoIncident(lastMs = day + 7_000, openedMs = day + 5_000)
        linkSim(twoSims, slot = 1)
        linkSim(twoSims, slot = 0)
        fx.event(NOW)

        executor().run(listOf(events7))

        for (id in listOf(a, b, otherType, simOne, nextDay, twoSims)) assertEquals(0, fx.count("incidents", "id = $id"), "incident $id")
        assertEquals(
            listOf(
                DailyCount("forwarding_changed", "", 1, day + 3_000, day + 4_000),
                DailyCount("sim_command", "", 5, day + 1_000, day + 9_000),
                DailyCount("sim_command", "0,1", 1, day + 5_000, day + 7_000),
                DailyCount("sim_command", "1", 1, day + 4_000, day + 6_000),
            ),
            dailyCounts("1972-06-19"),
        )
        assertEquals(1L, fx.count("info_daily_counts", "day = '1972-06-20'"))
    }

    @Test
    fun theDayOfADailyCountIsTheLocalDayOfTheStart() = runTest {
        // 23:30 UTC on a day is the next day at +05:30.
        val start = DAY * 900 + 23 * 60 * 60 * 1000L + 30 * 60 * 1000L
        infoIncident(lastMs = start + 1_000, openedMs = start)
        fx.event(NOW)

        executor(zone = java.time.ZoneId.of("Asia/Kolkata")).run(listOf(events7))

        assertEquals(0L, fx.count("info_daily_counts", "day = '1972-06-19'"))
        assertEquals(1L, fx.count("info_daily_counts", "day = '1972-06-20'"))
    }

    @Test
    fun aSecondRunAddsToTheCountOfTheSameDay() = runTest {
        val day = DAY * 900
        infoIncident(lastMs = day + 5_000, openedMs = day + 1_000, foldCount = 4)
        fx.event(NOW)
        executor().run(listOf(events7))
        infoIncident(lastMs = day + 8_000, openedMs = day + 500, foldCount = 6)

        executor().run(listOf(events7))

        assertEquals(listOf(DailyCount("sim_command", "", 10, day + 500, day + 8_000)), dailyCounts("1972-06-19"))
    }

    @Test
    fun aCountSaturatesAndNeverOverflows() = runTest {
        val day = DAY * 900
        db.execSQL(
            "INSERT INTO info_daily_counts (day, kind, sims, finding_count, start_ms, end_ms) " +
                "VALUES ('1972-06-19', 'sim_command', '', ${Long.MAX_VALUE - 1}, ${day + 1}, ${day + 2})",
        )
        infoIncident(lastMs = day + 5_000, openedMs = day + 1_000, foldCount = 9)
        fx.event(NOW)

        executor().run(listOf(events7))

        assertEquals(Long.MAX_VALUE, dailyCounts("1972-06-19").single().findings)
    }

    @Test
    fun anIncidentOfAnUnknownTypeIsDeletedWithoutACount() = runTest {
        val unknown = infoIncident(NOW - 10 * DAY, kind = "type_from_a_newer_app")
        fx.event(NOW)

        executor().run(listOf(events7))

        assertEquals(0, fx.count("incidents", "id = $unknown"))
        assertEquals(0L, fx.count("info_daily_counts"))
    }

    @Test
    fun aHeldInfoIncidentStaysAndIsNotCounted() = runTest {
        val held = infoIncident(NOW - 10 * DAY)
        fx.event(NOW)
        val executor = executor()
        val hold = holds.hold(NOW - 10 * DAY - 1, NOW - 10 * DAY + 1)

        executor.run(listOf(events7))
        assertEquals(1, fx.count("incidents", "id = $held"))
        assertEquals(0L, fx.count("info_daily_counts"))

        hold.close()
        executor.run(listOf(events7))
        assertEquals(0, fx.count("incidents", "id = $held"))
        assertEquals(1L, fx.count("info_daily_counts"))
    }

    @Test
    fun aPinnedRangeKeepsAnInfoIncidentAndItsCount() = runTest {
        val pinnedByRange = infoIncident(NOW - 10 * DAY)
        fx.pin(fromMs = NOW - 11 * DAY, toMs = NOW - 9 * DAY)
        fx.event(NOW)

        executor().run(listOf(events7))

        assertEquals(1, fx.count("incidents", "id = $pinnedByRange"))
        assertEquals(0L, fx.count("info_daily_counts"))
    }

    @Test
    fun theCountAndTheDeleteAreOneStepWhenTheCountTableIsMissing() = runTest {
        val quiet = infoIncident(NOW - 10 * DAY)
        fx.event(NOW)
        db.execSQL("DROP TABLE info_daily_counts")

        val report = executor().run(listOf(events7))

        // The count cannot be kept, so the incident stays.
        assertEquals(1, fx.count("incidents", "id = $quiet"))
        assertEquals(SkipReason.TABLE_MISSING, report.rules.single { it.table == "incidents" }.skipped)
    }

    @Test
    fun manyInfoIncidentsAreCountedInBatchesWithoutLoss() = runTest {
        val day = DAY * 900
        repeat(25) { infoIncident(lastMs = day + it, openedMs = day + it, foldCount = 2) }
        fx.event(NOW)

        executor(batchRows = 4).run(listOf(events7))

        assertEquals(0L, fx.count("incidents", "kind = 'sim_command'"))
        assertEquals(50L, dailyCounts("1972-06-19").single().findings)
    }

    @Test
    fun anOpenQuietIncidentStaysAtAnyAge() = runTest {
        // The correlator still holds the ID of an open incident and adds rows to it.
        val open = infoIncident(NOW - 200 * DAY, state = IncidentState.OPEN)
        val finding = fx.finding(open, NOW - 200 * DAY)
        val closed = infoIncident(NOW - 200 * DAY)
        fx.event(NOW)

        val report = executor().run(listOf(events7))

        assertEquals(1, fx.count("incidents", "id = $open"))
        assertEquals(1, fx.count("findings", "id = $finding"))
        assertEquals(0, fx.count("incidents", "id = $closed"))
        assertEquals(1, report.rules.single { it.table == "incidents" }.deletedByAge)
    }

    @Test
    fun evidenceOfAnOpenIncidentStaysAtAnyAge() = runTest {
        val open = fx.incident(NOW - 10 * DAY, state = IncidentState.OPEN)
        val closed = fx.incident(NOW - 300 * DAY)
        val openEvidence = fx.event(NOW - 40 * DAY)
        val closedEvidence = fx.event(NOW - 41 * DAY)
        fx.evidence(fx.finding(open, NOW - 10 * DAY), openEvidence)
        fx.evidence(fx.finding(closed, NOW - 300 * DAY), closedEvidence)

        executor().run(listOf(events7))

        assertTrue(fx.exists("events", openEvidence))
        assertFalse(fx.exists("events", closedEvidence))
    }

    @Test
    fun heldRangeStaysUntilTheHoldEnds() = runTest {
        val held = fx.event(NOW - 9 * DAY)
        val executor = executor()
        val hold = holds.hold(NOW - 9 * DAY - 1, NOW - 9 * DAY + 1)

        executor.run(listOf(events7))
        assertTrue(fx.exists("events", held))

        hold.close()
        executor.run(listOf(events7))
        assertFalse(fx.exists("events", held))
    }

    @Test
    fun linkedCellStaysAndOtherCellsAge() = runTest {
        val incident = fx.incident(NOW - 300 * DAY)
        fx.cell("lte:001-01:1:256", NOW - 200 * DAY)
        fx.cell("lte:001-01:1:257", NOW - 200 * DAY)
        fx.incidentCell(incident, "lte:001-01:1:256")
        // A fresh row: without recent data the clock guard treats the wall clock as far ahead and ages nothing.
        fx.cell("lte:001-01:1:300", NOW)

        executor().run(listOf(RetentionRule("cells", "last_seen_ms", 90.days, pinAware = true)))

        assertEquals(1, fx.count("cells", "cell_key = 'lte:001-01:1:256'"))
        assertEquals(0, fx.count("cells", "cell_key = 'lte:001-01:1:257'"))
    }

    @Test
    fun linkedTowerStaysAndOtherTowersAge() = runTest {
        val incident = fx.incident(NOW - 300 * DAY)
        val linked = fx.tower(1, 1, 5, 7, NOW - 200 * DAY)
        val other = fx.tower(1, 1, 5, 8, NOW - 200 * DAY)
        fx.incidentCell(incident, "lte:001-01:5:7")
        // A fresh row: without recent data the clock guard treats the wall clock as far ahead and ages nothing.
        val fresh = fx.tower(1, 1, 5, 9, NOW)

        executor().run(listOf(RetentionRule("towers", "last_seen_ms", 90.days, pinAware = true)))

        assertTrue(fx.exists("towers", linked))
        assertFalse(fx.exists("towers", other))
        assertTrue(fx.exists("towers", fresh))
    }

    // ---- Rules the executor refuses ------------------------------------------------------------

    @Test
    fun tableTheSchemaKeepsIsNeverDeleted() = runTest {
        fx.journal("77", NOW - 400 * DAY)
        val report = executor().run(listOf(RetentionRule("journal", "begun_ms", 1.days, pinAware = false)))
        assertEquals(SkipReason.NOT_RETAINED_BY_SCHEMA, report.rules.single().skipped)
        assertEquals(1, fx.count("journal"))
    }

    @Test
    fun missingTimeColumnSkipsTheRule() = runTest {
        val event = fx.event(NOW - 20 * DAY)
        val report = executor().run(listOf(RetentionRule("events", "created_ms", 1.days, pinAware = true)))
        assertEquals(SkipReason.TIME_COLUMN_MISSING, report.rules.single().skipped)
        assertTrue(fx.exists("events", event))
    }

    // ---- Capture slices and files ----------------------------------------------------------------

    @Test
    fun oldSliceAndItsFileAreDeletedButIncidentAndUnfinishedSlicesStay() = runTest {
        val incident = fx.incident(NOW - 300 * DAY)
        file("old.qmdl")
        file("kept.qmdl")
        file("writing.qmdl")
        val old = fx.slice(NOW - 20 * DAY, "old.qmdl")
        val ofIncident = fx.slice(NOW - 20 * DAY, "kept.qmdl", incidentId = incident)
        val writing = fx.slice(NOW - 20 * DAY, "writing.qmdl", state = "writing")

        val report = executor().run(listOf(RetentionRule("raw_slices", "created_ms", 7.days, pinAware = true)))

        assertFalse(fx.exists("raw_slices", old))
        assertTrue(fx.exists("raw_slices", ofIncident))
        assertTrue(fx.exists("raw_slices", writing))
        assertFalse(File(slicesDir, "old.qmdl").exists())
        assertTrue(File(slicesDir, "kept.qmdl").exists())
        assertEquals(1, report.filesDeleted)
        assertEquals(100, report.freedBytes)
        assertNull(fx.meta(RetentionMeta.PENDING_FILES))
    }

    @Test
    fun sizeCapDeletesTheOldestUntilTheRestFits() = runTest {
        val ids = (1..5).map { fx.slice(NOW - (10 - it) * DAY, "s$it.qmdl", sizeBytes = 100) }
        val rule = RetentionRule("raw_slices", "created_ms", Duration.INFINITE, pinAware = true, capBytes = 250)

        val report = executor().run(listOf(rule))

        assertEquals(listOf(false, false, false, true, true), ids.map { fx.exists("raw_slices", it) })
        assertEquals(3, report.rules.single().deletedByCap)
        assertEquals(300, report.rules.single().freedBytes)
    }

    @Test
    fun keptSlicesDoNotCountTowardTheCap() = runTest {
        val incident = fx.incident(NOW - 300 * DAY)
        fx.slice(NOW - 9 * DAY, "big.qmdl", sizeBytes = 10_000, incidentId = incident)
        val small = fx.slice(NOW - 8 * DAY, "small.qmdl", sizeBytes = 100)
        val rule = RetentionRule("raw_slices", "created_ms", Duration.INFINITE, pinAware = true, capBytes = 250)

        executor().run(listOf(rule))

        assertTrue(fx.exists("raw_slices", small))
    }

    @Test
    fun filesLeftFromAKilledRunAreDeletedFirst() = runTest {
        file("left.qmdl")
        fx.putMeta(RetentionMeta.PENDING_FILES, "left.qmdl")

        val report = executor().run(emptyList())

        assertFalse(File(slicesDir, "left.qmdl").exists())
        assertEquals(1, report.filesDeleted)
        assertNull(fx.meta(RetentionMeta.PENDING_FILES))
    }

    @Test
    fun fileNameWithAFolderPartIsNeverTouched() = runTest {
        val outside = File(slicesDir.parentFile, "outside-${slicesDir.name}").also { it.writeBytes(ByteArray(1)) }
        try {
            fx.putMeta(RetentionMeta.PENDING_FILES, "../${outside.name}")
            val report = executor().run(emptyList())
            assertTrue(outside.exists())
            assertEquals(1, report.unsafeFileNames)
            assertNull(fx.meta(RetentionMeta.PENDING_FILES))
        } finally {
            outside.delete()
        }
    }

    /** A capture file that cannot be deleted now: a folder that is not empty has its name. */
    private fun stuckFile(name: String): File = File(slicesDir, name).also { folder ->
        folder.mkdir()
        File(folder, "inner").writeBytes(ByteArray(1))
    }

    @Test
    fun aFullFileListKeepsTheSliceRowsSoNoFileIsLeftWithoutAName() = runTest {
        val stuck = listOf(stuckFile("stuck1.qmdl"), stuckFile("stuck2.qmdl"))
        try {
            fx.putMeta(RetentionMeta.PENDING_FILES, "stuck1.qmdl\nstuck2.qmdl")
            file("old.qmdl")
            val old = fx.slice(NOW - 20 * DAY, "old.qmdl")
            val rule = RetentionRule("raw_slices", "created_ms", 7.days, pinAware = true)

            val first = executor(maxPendingFiles = 2).run(listOf(rule))

            // No name was dropped from the list, and the slice row still names its file.
            assertEquals("stuck1.qmdl\nstuck2.qmdl", fx.meta(RetentionMeta.PENDING_FILES))
            assertTrue(fx.exists("raw_slices", old))
            assertTrue(File(slicesDir, "old.qmdl").exists())
            assertEquals(2, first.fileDeleteFailures)

            // The stuck files can be deleted now: the next run deletes them, then the slice and its file.
            stuck.forEach { File(it, "inner").delete() }
            val second = executor(maxPendingFiles = 2).run(listOf(rule))

            assertFalse(fx.exists("raw_slices", old))
            assertFalse(File(slicesDir, "old.qmdl").exists())
            stuck.forEach { assertFalse(it.exists()) }
            assertEquals(3, second.filesDeleted)
            assertNull(fx.meta(RetentionMeta.PENDING_FILES))
        } finally {
            stuck.forEach { File(it, "inner").delete() }
        }
    }

    @Test
    fun withRoomForOneNameEachBatchDeletesOneSliceAndItsFile() = runTest {
        val stuck = stuckFile("stuck.qmdl")
        try {
            fx.putMeta(RetentionMeta.PENDING_FILES, "stuck.qmdl")
            val slices = (1..3).map { n ->
                file("old$n.qmdl")
                fx.slice(NOW - (20 - n) * DAY, "old$n.qmdl")
            }

            val report = executor(maxPendingFiles = 2).run(listOf(RetentionRule("raw_slices", "created_ms", 7.days, pinAware = true)))

            slices.forEach { assertFalse(fx.exists("raw_slices", it)) }
            (1..3).forEach { assertFalse(File(slicesDir, "old$it.qmdl").exists()) }
            assertEquals(3, report.filesDeleted)
            assertEquals("stuck.qmdl", fx.meta(RetentionMeta.PENDING_FILES))
        } finally {
            File(stuck, "inner").delete()
        }
    }

    // ---- Total cap ---------------------------------------------------------------------------

    private val smallCap = TotalCap(capBytes = 1_000, startPermille = 950, targetPermille = 900)

    @Test
    fun trimDeletesTheOldestQmdlSlicesFirst() = runTest {
        val pcap = fx.slice(NOW - 10 * DAY, "a.pcap", sizeBytes = 60, kind = "pcap")
        val older = fx.slice(NOW - 2 * DAY, "b.qmdl", sizeBytes = 60)
        val newer = fx.slice(NOW - 1 * DAY, "c.qmdl", sizeBytes = 60)
        val event = fx.event(NOW - 5 * DAY)

        val report = executor(budget = budget { 1_000L }, totalCap = smallCap)
            .run(listOf(RetentionRule("events", "ts_ms", 365.days, pinAware = true)))

        // 100 bytes over the target: both QMDL slices go, and nothing else.
        assertFalse(fx.exists("raw_slices", older))
        assertFalse(fx.exists("raw_slices", newer))
        assertTrue(fx.exists("raw_slices", pcap))
        assertTrue(fx.exists("events", event))
        assertEquals(TrimStatus.REACHED_TARGET, report.trim?.status)
        assertEquals(2, report.trim?.deletedCaptureSlices)
    }

    @Test
    fun trimThenDeletesOtherCategoriesOldestFirstAndKeepsPins() = runTest {
        val incident = fx.incident(NOW - 300 * DAY)
        val pcap = fx.slice(NOW - 10 * DAY, "a.pcap", sizeBytes = 60, kind = "pcap")
        val pinnedSlice = fx.slice(NOW - 20 * DAY, "p.qmdl", sizeBytes = 60, incidentId = incident)
        val qmdl = fx.slice(NOW - 2 * DAY, "b.qmdl", sizeBytes = 60)
        val pinnedEvent = fx.event(NOW - 30 * DAY)
        fx.pinEvent(incident, pinnedEvent)
        val events = (1..50).map { fx.event(NOW - 9 * DAY + it) }

        val report = executor(budget = budget { 100_000L }, totalCap = smallCap)
            .run(listOf(RetentionRule("events", "ts_ms", 365.days, pinAware = true)))

        assertFalse(fx.exists("raw_slices", qmdl))
        assertFalse(fx.exists("raw_slices", pcap))
        assertTrue(fx.exists("raw_slices", pinnedSlice))
        assertTrue(fx.exists("events", pinnedEvent))
        assertTrue(events.none { fx.exists("events", it) })
        assertEquals(TrimStatus.NOTHING_LEFT, report.trim?.status)
    }

    @Test
    fun trimTakesOtherRowsInAgeOrder() = runTest {
        val events = (1..20).map { fx.event(NOW - 9 * DAY + it) }
        // One event row is about 30 bytes by the length estimate. 60 bytes over the target take a few rows.
        val report = executor(budget = budget { 960L }, totalCap = smallCap, batchRows = 1)
            .run(listOf(RetentionRule("events", "ts_ms", 365.days, pinAware = true)))

        val alive = events.map { fx.exists("events", it) }
        val firstAlive = alive.indexOf(true)
        assertTrue(firstAlive > 0)
        assertTrue(alive.drop(firstAlive).all { it })
        assertEquals(TrimStatus.REACHED_TARGET, report.trim?.status)
    }

    @Test
    fun trimDoesNothingBelowTheStartOrWithoutAKnownSize() = runTest {
        val slice = fx.slice(NOW - 2 * DAY, "b.qmdl", sizeBytes = 60)
        assertEquals(TrimStatus.BELOW_START, executor(budget = budget { 900L }, totalCap = smallCap).run(emptyList()).trim?.status)
        assertEquals(TrimStatus.USAGE_UNKNOWN, executor(budget = budget { null }, totalCap = smallCap).run(emptyList()).trim?.status)
        assertEquals(TrimStatus.NOT_CONFIGURED, executor().run(emptyList()).trim?.status)
        assertTrue(fx.exists("raw_slices", slice))
    }

    // ---- Clock -------------------------------------------------------------------------------

    @Test
    fun forwardJumpInTheSameBootDoesNotDeleteEarly() = runTest {
        val event = fx.event(NOW - 6 * DAY)
        val executor = executor()
        executor.run(listOf(events7))

        clock.wall = NOW + 365 * DAY
        clock.elapsed += 60 * 60 * 1000
        val report = executor.run(listOf(events7))

        assertEquals(ClockAdjustment.FORWARD_JUMP_IN_BOOT, report.clockAdjustment)
        assertEquals(NOW + 60 * 60 * 1000, report.nowMs)
        assertTrue(fx.exists("events", event))
    }

    @Test
    fun clockFarAheadAfterABootIsLimited() = runTest {
        val event = fx.event(NOW - 50 * DAY)
        fx.event(NOW)
        clock.wall = NOW + 400 * DAY

        val report = executor().run(listOf(RetentionRule("events", "ts_ms", 90.days, pinAware = true)))

        assertEquals(ClockAdjustment.FAR_AHEAD_AFTER_BOOT, report.clockAdjustment)
        assertEquals(NOW + ClockGuard.MAX_AHEAD_AFTER_BOOT_MS, report.nowMs)
        assertTrue(fx.exists("events", event))
    }

    @Test
    fun invalidClockDeletesNothing() = runTest {
        val event = fx.event(0)
        clock.wall = -1
        val report = executor().run(listOf(events7))
        assertEquals(RetentionOutcome.CLOCK_INVALID, report.outcome)
        assertTrue(fx.exists("events", event))
    }

    // ---- Run state ---------------------------------------------------------------------------

    @Test
    fun lastRunReportsTheCompletedRun() = runTest {
        fx.event(NOW - 8 * DAY)
        val executor = executor()
        assertEquals(RunStatus.NEVER, executor.lastRun().status)

        executor.run(listOf(events7))

        val state = executor.lastRun()
        assertEquals(RunStatus.COMPLETED, state.status)
        assertEquals(NOW, state.startedMs)
        assertEquals(1, state.deletedRows)
    }

    @Test
    fun runThatDidNotEndIsReportedAsInterrupted() = runTest {
        fx.putMeta(RetentionMeta.STATUS, RetentionExecutor.STATUS_RUNNING)
        val executor = executor()
        assertEquals(RunStatus.INTERRUPTED, executor.lastRun().status)

        val report = executor.run(listOf(events7))

        assertTrue(report.resumedAfterInterruption)
        assertEquals(RunStatus.COMPLETED, executor.lastRun().status)
    }

    @Test
    fun unknownStoredStatusReadsAsUnknown() = runTest {
        fx.putMeta(RetentionMeta.STATUS, "paused")
        assertEquals(RunStatus.UNKNOWN, executor().lastRun().status)
    }

    @Test
    fun secondRunWhileOneRunsDoesNothing() = runTest {
        val gate = CompletableDeferred<Long?>()
        val executor = executor(budget = budget { gate.await() }, totalCap = smallCap)
        val first = async { executor.run(emptyList()) }
        runCurrent()

        assertEquals(RetentionOutcome.ALREADY_RUNNING, executor.run(emptyList()).outcome)
        assertEquals(RunStatus.RUNNING, executor.lastRun().status)

        gate.complete(0L)
        assertEquals(RetentionOutcome.COMPLETED, first.await().outcome)
    }

    @Test
    fun cancelledRunIsRecordedAsInterrupted() = runTest {
        val gate = CompletableDeferred<Long?>()
        val executor = executor(budget = budget { gate.await() }, totalCap = smallCap)
        val first = async { executor.run(emptyList()) }
        runCurrent()

        first.cancel()
        runCurrent()

        assertEquals(RunStatus.INTERRUPTED, executor.lastRun().status)
    }

    // ---- Preview -----------------------------------------------------------------------------

    @Test
    fun previewCountsWithoutDeleting() = runTest {
        fx.event(NOW - 8 * DAY)
        fx.event(NOW - 9 * DAY)
        fx.event(NOW - 1 * DAY)
        (1..3).forEach { fx.slice(NOW - it * DAY, "s$it.qmdl", sizeBytes = 100) }

        val preview = executor().preview(
            listOf(
                events7,
                RetentionRule("raw_slices", "created_ms", Duration.INFINITE, pinAware = true, capBytes = 150),
            ),
        )

        assertEquals(4, preview.rows)
        assertEquals(3, fx.count("events"))
        assertEquals(3, fx.count("raw_slices"))
        assertEquals(2, preview.rules.single { it.table == "raw_slices" }.deletedByCap)
        assertEquals(200, preview.rules.single { it.table == "raw_slices" }.freedBytes)
    }
}
