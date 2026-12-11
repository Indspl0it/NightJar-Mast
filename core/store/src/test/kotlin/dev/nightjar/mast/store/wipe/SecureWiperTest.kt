package dev.nightjar.mast.store.wipe

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.store.api.IncidentState
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.db.SchemaRetention
import dev.nightjar.mast.store.export.bundle.ExportFiles
import dev.nightjar.mast.store.retention.RetentionFixture
import dev.nightjar.mast.store.retention.RetentionHolds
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
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecureWiperTest {
    private lateinit var room: NightJarDatabase
    private lateinit var db: SupportSQLiteDatabase
    private lateinit var fx: RetentionFixture
    private lateinit var base: File
    private lateinit var slicesDir: File
    private lateinit var exportDir: File
    private lateinit var dataRoot: File
    private lateinit var marker: File

    private var authorized = true
    private var authAsks = 0
    private var ringAnswer: Boolean? = true
    private var ringCalls = 0
    private var keysDestroyed = 0
    private var databaseClosed = 0

    @Before
    fun setUp() {
        room = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        db = room.openHelper.writableDatabase
        fx = RetentionFixture(db)
        base = Files.createTempDirectory("wipe").toFile()
        slicesDir = File(base, "data/files/slices").apply { mkdirs() }
        exportDir = File(base, "data/cache/exports").apply { mkdirs() }
        dataRoot = File(base, "data")
        marker = File(base, "data/no_backup/wipe-all.pending")
    }

    @After
    fun tearDown() {
        room.close()
        base.deleteRecursively()
    }

    private fun TestScope.wiper(
        batchRows: Int = SecureWiper.MAX_BATCH_ROWS,
        keyLost: Boolean = false,
        databaseUnreadable: Boolean = false,
        afterChange: () -> Unit = {},
    ) = SecureWiper(
        database = {
            // A lost store key: the open fails the way the keyed open helper fails.
            if (databaseUnreadable) throw IllegalStateException("The database key is not available")
            db
        },
        slicesDir = slicesDir,
        exports = ExportFiles(exportDir),
        holds = RetentionHolds(),
        authorizer = {
            authAsks++
            authorized
        },
        ring = ringAnswer?.let { answer ->
            BridgeRingClearer {
                ringCalls++
                answer
            }
        },
        keys = KeyShredder {
            keysDestroyed++
            true
        },
        storage = AppStorage(
            roots = listOf(dataRoot),
            keepNames = setOf("lib"),
            marker = marker,
            closeDatabase = { databaseClosed++ },
        ),
        clock = { NOW },
        dispatcher = UnconfinedTestDispatcher(testScheduler),
        batchRows = batchRows,
        afterChange = afterChange,
        keyLost = { keyLost },
    )

    private fun sliceFile(name: String): File = File(slicesDir, name).also { it.writeBytes(ByteArray(4)) }

    private fun exportFile(): File = File(exportDir, "nightjar-evidence-1.zip").also { it.writeBytes(ByteArray(2)) }

    /** Next raw frame reference. Frames are unique per boot and reference. */
    private var nextRawRef = 1L

    private fun frame(tsMs: Long): Long {
        db.execSQL(
            "INSERT INTO raw_frames (boot_id, raw_ref, ts_ms, codec) VALUES ('b1', ?, ?, 'hdlc')",
            arrayOf<Any?>(nextRawRef++, tsMs),
        )
        return lastRowId()
    }

    private fun lastRowId(): Long = db.query("SELECT last_insert_rowid()").use { c ->
        c.moveToFirst()
        c.getLong(0)
    }

    private fun wipeLog(): List<String> = db.query("SELECT scope FROM wipe_log ORDER BY id").use { c ->
        buildList { while (c.moveToNext()) add(c.getString(0)) }
    }

    private fun journal(txn: String, state: String, revertOf: String? = null) {
        db.execSQL(
            "INSERT INTO journal (txn_id, feature_id, action_id, mechanism, target, state, `trigger`, begun_ms, " +
                "committed_ms, revert_of_txn) VALUES (?, 'block_2g', 'set_pref', 'framework', " +
                "'preferred_network', ?, 'preset', 1, 1, ?)",
            arrayOf<Any?>(txn, state, revertOf),
        )
    }

    @Test
    fun older_than_deletes_unpinned_old_rows_and_files_and_logs_one_row() = runTest {
        val old = NOW - 10 * DAY
        val recent = NOW - 2 * DAY
        val oldEvent = fx.event(old)
        val pinnedEvent = fx.event(old + 1_000)
        fx.pin(old + 500, old + 1_500)
        val recentEvent = fx.event(recent)
        val oldFrame = frame(old)
        val oldSlice = fx.slice(createdMs = old, fileName = "old.qmdl")
        sliceFile("old.qmdl")
        val keptFile = sliceFile("recent.qmdl")
        fx.slice(createdMs = recent, fileName = "recent.qmdl")
        val export = exportFile()

        val result = wiper().wipe(WipeScope.OlderThan(7))

        val done = assertIs<WipeResult.Done>(result)
        assertFalse(done.resumed)
        assertNull(done.ringCleared)
        assertFalse(fx.exists("events", oldEvent))
        assertTrue(fx.exists("events", pinnedEvent))
        assertTrue(fx.exists("events", recentEvent))
        assertFalse(fx.exists("raw_frames", oldFrame))
        assertFalse(fx.exists("raw_slices", oldSlice))
        assertFalse(File(slicesDir, "old.qmdl").exists())
        assertTrue(keptFile.exists())
        assertFalse(export.exists())
        assertEquals(listOf("older_than:7"), wipeLog())
        assertNull(fx.meta(SecureWiper.PENDING))
        assertNull(fx.meta(SecureWiper.PENDING_FILES))
        assertEquals(1, authAsks)
    }

    @Test
    fun deletes_run_in_batches_until_nothing_is_left() = runTest {
        repeat(7) { fx.event(NOW - 30 * DAY + it) }

        val result = wiper(batchRows = 2).wipe(WipeScope.OlderThan(7))

        assertEquals(7L, assertIs<WipeResult.Done>(result).deletedRows)
        assertEquals(0L, fx.count("events"))
    }

    @Test
    fun deleting_an_incident_removes_its_rows_pins_frames_and_slices_only() = runTest {
        val target = fx.incident(NOW - DAY)
        val other = fx.incident(NOW - DAY)
        val finding = fx.finding(target, NOW - DAY)
        val event = fx.event(NOW - DAY)
        fx.evidence(finding, event)
        fx.pinEvent(target, event)
        fx.incidentCell(target, "test-cell-1")
        fx.pin(1_000, 2_000, incidentId = target)
        fx.pin(5_000, 6_000, incidentId = other)
        val ownFrame = frame(1_500)
        val sharedFrame = frame(5_500)
        val freeFrame = frame(9_000)
        fx.slice(createdMs = NOW - DAY, fileName = "incident.qmdl", incidentId = target)
        val slice = sliceFile("incident.qmdl")
        val otherSlice = sliceFile("other.qmdl")
        fx.slice(createdMs = NOW - DAY, fileName = "other.qmdl", incidentId = other)

        val result = wiper().wipe(WipeScope.Incident(target))

        assertIs<WipeResult.Done>(result)
        assertFalse(fx.exists("incidents", target))
        assertTrue(fx.exists("incidents", other))
        assertEquals(0L, fx.count("findings", "incident_id = $target"))
        assertEquals(0L, fx.count("finding_evidence", "finding_id = $finding"))
        assertEquals(0L, fx.count("pinned_events", "incident_id = $target"))
        assertEquals(0L, fx.count("incident_cells", "incident_id = $target"))
        assertEquals(0L, fx.count("pins", "incident_id = $target"))
        assertEquals(1L, fx.count("pins", "incident_id = $other"))
        assertFalse(fx.exists("raw_frames", ownFrame))
        assertTrue(fx.exists("raw_frames", sharedFrame))
        assertTrue(fx.exists("raw_frames", freeFrame))
        assertFalse(slice.exists())
        assertTrue(otherSlice.exists())
        // The event itself is history, not a child of the incident: retention ages it.
        assertTrue(fx.exists("events", event))
        assertEquals(listOf("incident"), wipeLog())
    }

    @Test
    fun an_open_or_missing_incident_changes_nothing() = runTest {
        val open = fx.incident(NOW - DAY, state = IncidentState.OPEN)

        assertEquals(WipeResult.IncidentOpen, wiper().wipe(WipeScope.Incident(open)))
        assertEquals(WipeResult.IncidentNotFound, wiper().wipe(WipeScope.Incident(open + 100)))

        assertTrue(fx.exists("incidents", open))
        assertTrue(wipeLog().isEmpty())
        assertNull(fx.meta(SecureWiper.PENDING))
    }

    @Test
    fun all_history_keeps_what_restore_needs_and_leaves_one_log_row() = runTest {
        db.execSQL("INSERT INTO wipe_log (ts_ms, scope) VALUES (1, 'incident')")
        fx.sim(1)
        fx.journal("1", NOW - DAY)
        db.execSQL(
            "INSERT INTO desired_state (sim_id, feature_id, value, source, computed_ms) " +
                "VALUES (1, 'block_2g', 'on', 'user', 1)",
        )
        db.execSQL(
            "INSERT INTO analyzer_state (analyzer_id, sim_id, analyzer_version, state, checkpoint_ms) " +
                "VALUES ('network_downgrade', 1, 1, X'00', 1)",
        )
        db.execSQL(
            "INSERT INTO analyzer_history (sim_slot, analyzer_id, codec_version, payload, updated_at_ms) " +
                "VALUES (1, 'sim_swap', 1, X'00', 1)",
        )
        db.execSQL("INSERT INTO area_learning (iccid_hash, area_key, day) VALUES ('sim-a', 'gps:ezs42', 20000)")
        db.execSQL(
            "INSERT INTO baseline_held (id, iccid_hash, kind, plmn, metric, cluster, value_a, value_b, value_c, " +
                "tainted, waiting_for) VALUES (1, 'sim-a', 0, '001-01', 'si_rereads_per_hour', NULL, 1, 2, 0, 0, '7')",
        )
        val incident = fx.incident(NOW - DAY)
        fx.pin(1_000, 2_000, incidentId = incident)
        val event = fx.event(NOW - DAY)
        fx.pinEvent(incident, event)
        fx.tower(1, 1, 1, 2, NOW)
        frame(NOW)
        sliceFile("any.qmdl")
        fx.slice(createdMs = NOW, fileName = "any.qmdl", incidentId = incident)
        sliceFile("orphan.qmdl")
        val export = exportFile()

        val result = wiper().wipe(WipeScope.AllHistory)

        val done = assertIs<WipeResult.Done>(result)
        assertEquals(true, done.ringCleared)
        assertTrue(done.vacuumed)
        assertEquals(1, ringCalls)
        val emptied = listOf(
            "events",
            "incidents",
            "pins",
            "pinned_events",
            "raw_frames",
            "raw_slices",
            "analyzer_state",
            "analyzer_history",
            "area_learning",
            "baseline_held",
        )
        for (table in emptied) {
            assertEquals(0L, fx.count(table), table)
        }
        assertEquals(0L, fx.count("towers", "source = 'own'"))
        assertEquals(1L, fx.count("journal"))
        assertEquals(1L, fx.count("desired_state"))
        assertEquals(1L, fx.count("sims"))
        assertTrue(slicesDir.listFiles().orEmpty().isEmpty())
        assertFalse(export.exists())
        assertEquals(listOf("all_history"), wipeLog())
    }

    @Test
    fun all_history_without_a_bridge_reports_the_ring_as_not_cleared() = runTest {
        ringAnswer = null

        val done = assertIs<WipeResult.Done>(wiper().wipe(WipeScope.AllHistory))

        assertNull(done.ringCleared)
    }

    @Test
    fun a_wipe_without_a_fresh_authentication_changes_nothing() = runTest {
        authorized = false
        val event = fx.event(NOW - 30 * DAY)
        val export = exportFile()

        for (scope in listOf(WipeScope.OlderThan(1), WipeScope.AllHistory, WipeScope.RemoveAll)) {
            assertEquals(WipeResult.NotAuthorized, wiper().wipe(scope))
        }

        assertTrue(fx.exists("events", event))
        assertTrue(export.exists())
        assertEquals(0, keysDestroyed)
        assertTrue(wipeLog().isEmpty())
    }

    @Test
    fun remove_all_is_refused_while_an_enforcement_change_is_active() = runTest {
        journal("1", "committed")
        val file = File(dataRoot, "files/keep.bin").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1))
        }

        assertFalse(wiper().canRemoveAll())
        assertEquals(WipeResult.EnforcementActive, wiper().wipe(WipeScope.RemoveAll))
        assertTrue(file.exists())
        assertEquals(0, keysDestroyed)

        // A transaction still in progress counts as active too.
        journal("2", "begun")
        assertFalse(wiper().canRemoveAll())
    }

    @Test
    fun remove_all_destroys_the_keys_and_deletes_every_file_but_the_library_link() = runTest {
        journal("1", "reverted")
        journal("2", "committed")
        journal("3", "committed", revertOf = "2")
        val dbFile = File(dataRoot, "databases/nightjar.db").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(8))
        }
        val lib = File(dataRoot, "lib/libbridge.so").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1))
        }
        sliceFile("a.qmdl")
        exportFile()

        assertTrue(wiper().canRemoveAll())
        val result = wiper().wipe(WipeScope.RemoveAll)

        val removed = assertIs<WipeResult.RemovedAll>(result)
        assertTrue(removed.keysDestroyed)
        assertEquals(0, removed.leftoverFiles)
        assertEquals(1, keysDestroyed)
        assertEquals(1, databaseClosed)
        assertFalse(dbFile.exists())
        assertFalse(slicesDir.exists())
        assertFalse(exportDir.exists())
        assertFalse(marker.exists())
        assertTrue(lib.exists())
        assertEquals(setOf("lib"), dataRoot.listFiles().orEmpty().map { it.name }.toSet())
    }

    @Test
    fun start_fresh_changes_nothing_while_no_store_key_is_lost() = runTest {
        val file = File(dataRoot, "files/keep.bin").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1))
        }

        assertEquals(WipeResult.KeyNotLost, wiper(keyLost = false).startFresh())

        assertTrue(file.exists())
        assertEquals(0, keysDestroyed)
        assertEquals(0, authAsks, "No authentication is asked for a start fresh that cannot run")
        assertFalse(marker.exists())
    }

    @Test
    fun start_fresh_with_a_lost_key_skips_the_journal_and_removes_everything() = runTest {
        // An active change in the journal refuses "Remove all", but the journal of a lost key cannot
        // be read, so start fresh does not ask it.
        journal("1", "committed")
        val dbFile = File(dataRoot, "databases/nightjar.db").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(8))
        }
        val lib = File(dataRoot, "lib/libbridge.so").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1))
        }

        val result = wiper(keyLost = true, databaseUnreadable = true).startFresh()

        val removed = assertIs<WipeResult.RemovedAll>(result)
        assertTrue(removed.keysDestroyed)
        assertFalse(removed.resumed)
        assertEquals(1, keysDestroyed)
        assertEquals(1, authAsks)
        assertFalse(dbFile.exists())
        assertFalse(marker.exists())
        assertTrue(lib.exists())
    }

    @Test
    fun start_fresh_without_a_fresh_authentication_changes_nothing() = runTest {
        authorized = false
        val dbFile = File(dataRoot, "databases/nightjar.db").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(8))
        }

        assertEquals(WipeResult.NotAuthorized, wiper(keyLost = true, databaseUnreadable = true).startFresh())

        assertTrue(dbFile.exists())
        assertEquals(0, keysDestroyed)
        assertFalse(marker.exists())
    }

    @Test
    fun a_wipe_stopped_mid_way_is_finished_on_restart() = runTest {
        repeat(5) { fx.event(NOW - 30 * DAY + it) }
        var calls = 0
        val crashing = wiper(batchRows = 2) {
            calls++
            if (calls == 1) throw ProcessKilled()
        }

        assertFailsWith<ProcessKilled> { crashing.wipe(WipeScope.OlderThan(7)) }
        // The first batch committed, the mark shows the wipe as not finished.
        assertEquals(3L, fx.count("events"))
        assertEquals("older_than:7", fx.meta(SecureWiper.PENDING))
        assertTrue(wipeLog().isEmpty())

        val resumed = wiper().resumeInterrupted()

        val done = assertIs<WipeResult.Done>(resumed)
        assertTrue(done.resumed)
        assertEquals(0L, fx.count("events"))
        assertEquals(listOf("older_than:7"), wipeLog())
        assertNull(fx.meta(SecureWiper.PENDING))
        assertNull(wiper().resumeInterrupted())
    }

    @Test
    fun an_interrupted_incident_wipe_finishes_its_files() = runTest {
        val incident = fx.incident(NOW - DAY)
        fx.putMeta(SecureWiper.PENDING, "incident:$incident")
        // The rows went before the stop; only the file and the log row remain.
        fx.putMeta(SecureWiper.PENDING_FILES, "left.qmdl")
        val file = sliceFile("left.qmdl")
        db.execSQL("DELETE FROM incidents WHERE id = $incident")

        val done = assertIs<WipeResult.Done>(wiper().resumeInterrupted())

        assertTrue(done.resumed)
        assertFalse(file.exists())
        assertEquals(listOf("incident"), wipeLog())
        assertNull(fx.meta(SecureWiper.PENDING_FILES))
    }

    @Test
    fun an_interrupted_remove_all_is_finished_without_the_database() = runTest {
        marker.parentFile?.mkdirs()
        marker.createNewFile()
        val file = File(dataRoot, "files/left.bin").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1))
        }

        val removed = assertIs<WipeResult.RemovedAll>(wiper().resumeInterrupted())

        assertTrue(removed.resumed)
        assertFalse(file.exists())
        assertFalse(marker.exists())
        assertEquals(1, keysDestroyed)
        // No new authentication and no ring clear: the user confirmed the removal before the stop.
        assertEquals(0, authAsks)
        assertEquals(0, ringCalls)
    }

    @Test
    fun an_unknown_pending_mark_is_dropped() = runTest {
        fx.putMeta(SecureWiper.PENDING, "shred_everything")

        val failed = assertIs<WipeResult.Failed>(wiper().resumeInterrupted())

        assertFalse(failed.resumable)
        assertNull(fx.meta(SecureWiper.PENDING))
        assertTrue(wipeLog().isEmpty())
    }

    @Test
    fun pending_marks_read_back_as_their_scope() {
        for (scope in listOf(WipeScope.OlderThan(30), WipeScope.Incident(12), WipeScope.AllHistory)) {
            assertEquals(scope, SecureWiper.parsePending(SecureWiper.pendingText(scope)))
        }
        assertNull(SecureWiper.parsePending("older_than:0"))
        assertNull(SecureWiper.parsePending("incident:x"))
        assertFalse(SecureWiper.isPlainFileName("../db"))
        assertFalse(SecureWiper.isPlainFileName(".."))
        assertTrue(SecureWiper.isPlainFileName("a-1.qmdl"))
    }

    @Test
    fun every_table_is_either_kept_or_emptied_by_the_full_history_wipe() {
        val all = SchemaRetention.byTable.keys
        val emptied = SecureWiper.allHistoryTables().toSet()
        assertEquals(all, emptied + SecureWiper.KEPT_TABLES)
        assertTrue((emptied intersect SecureWiper.KEPT_TABLES).isEmpty())
        assertTrue("baselines" in emptied)
        assertTrue("exports" in emptied)
    }

    private class ProcessKilled : RuntimeException("stopped")

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000
        const val NOW = 1_800_000_000_000L
    }
}
