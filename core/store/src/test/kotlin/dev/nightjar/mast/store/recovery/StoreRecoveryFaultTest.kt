package dev.nightjar.mast.store.recovery

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.DroppedInterval
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.GapCause
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.StoreHealth
import dev.nightjar.mast.store.crypto.KeyedOpenHelper
import dev.nightjar.mast.store.crypto.StoreHealthSink
import dev.nightjar.mast.store.crypto.StoreKeys
import dev.nightjar.mast.store.crypto.isCorruption
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.db.StoreHealthMonitor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Fault injection: a real database file gets the root page of a table overwritten, then recovery runs end to end.
 *
 * The test opens the database through the same callback and helper wrappers as the store, on
 * the platform SQLite without encryption (Robolectric has no SQLCipher library).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreRecoveryFaultTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val monitor = StoreHealthMonitor()
    private val reported = mutableListOf<StoreHealth.State>()
    private val sink = StoreHealthSink { state, cause ->
        synchronized(reported) { reported += state }
        monitor.report(state, cause)
    }
    private val host = FileHost()
    private val writer = QueueWriter()
    private val rescored = mutableListOf<Pair<Long, Long>>()

    @Before
    fun clean() {
        context.getDatabasePath(StoreKeys.DATABASE_NAME).parentFile?.mkdirs()
    }

    @After
    fun closeAll() {
        host.current?.close()
    }

    @Test
    fun aCorruptTablePageIsRecoveredEndToEnd() = runTest {
        val dbFile = host.databaseFile
        val corruptTable = populateAndCorruptFirstTable()
        assertThat(corruptTable).isNotIn(TableSalvager.ORDER + "events")
        val corruptSize = dbFile.length()

        val ring = FakeRing(
            listOf(event(seq = 900, tsMs = RING_OLDEST), event(seq = 901, tsMs = RING_OLDEST + MINUTE)),
        )
        val recovery = recovery(ring)
        StoreRecoveryWatcher(monitor, recovery).start(backgroundScope)
        runCurrent()

        // A live event arrives while the database is broken: the writer keeps it queued.
        assertThat(writer.offer(QueuedRow.Event(event(seq = 950, tsMs = NOW - MINUTE)))).isTrue()

        // The fault: a read of the corrupt table raises SQLite's corruption error.
        val error = runCatching {
            host.open().query("SELECT * FROM `$corruptTable`").use { cursor -> while (cursor.moveToNext()) { /* read every row */ } }
        }.exceptionOrNull()
        assertThat(error).isNotNull()
        assertThat(isCorruption(checkNotNull(error))).isTrue()
        // The open helper or the corruption callback reported CORRUPT. Report it here too when the
        // platform raised the error without a callback; the store health ignores a repeat.
        if (recovery.status.value == RecoveryStatus.Idle) {
            sink.report(StoreHealth.State.CORRUPT, error)
        }
        // The watcher runs in backgroundScope, and advanceUntilIdle() does not wait for background work.
        runCurrent()

        // The corrupt file is moved and kept, never deleted.
        val rotated = File(dbFile.parentFile, "${StoreKeys.DATABASE_NAME}${CorruptFileRotator.CORRUPT_MARK}$NOW")
        assertThat(rotated.exists()).isTrue()
        assertThat(rotated.length()).isEqualTo(corruptSize)

        // The health went CORRUPT, then RECOVERING on the fresh database, then OPEN.
        assertThat(reported).containsAtLeast(
            StoreHealth.State.CORRUPT,
            StoreHealth.State.RECOVERING,
            StoreHealth.State.OPEN,
        ).inOrder()
        assertThat(monitor.state.value).isEqualTo(StoreHealth.State.OPEN)

        // The salvaged tables are back in the fresh database.
        val fresh = host.open()
        assertThat(column(fresh, "SELECT txn_id FROM journal ORDER BY txn_id"))
            .containsExactly("t1", "t2", "t3")
            .inOrder()
        assertThat(count(fresh, "backups")).isEqualTo(1)
        assertThat(count(fresh, "policy_state")).isEqualTo(1)
        assertThat(count(fresh, "sims")).isEqualTo(1)
        assertThat(count(fresh, "baselines")).isEqualTo(1)
        assertThat(count(fresh, "incidents")).isEqualTo(1)
        assertThat(count(fresh, "incident_sims")).isEqualTo(1)
        assertThat(count(fresh, "findings")).isEqualTo(1)
        assertThat(count(fresh, "finding_evidence")).isEqualTo(1)

        // The ring events and the live event are in the fresh database; the old events are not.
        assertThat(column(fresh, "SELECT seq FROM events ORDER BY seq"))
            .containsExactly("900", "901", "950")
            .inOrder()
        assertThat(rescored).containsExactly(RING_OLDEST to NOW)

        // One gap covers the lost history: from the oldest old event to the oldest ring event.
        fresh.query("SELECT start_ms, end_ms, cause FROM monitoring_gaps").use { cursor ->
            assertThat(cursor.count).isEqualTo(1)
            cursor.moveToFirst()
            assertThat(cursor.getLong(0)).isEqualTo(T0)
            assertThat(cursor.getLong(1)).isEqualTo(RING_OLDEST)
            assertThat(cursor.getString(2)).isEqualTo(GapCause.DB_RECOVERY)
        }

        val done = recovery.status.value as RecoveryStatus.Done
        assertThat(done.outcome.rebuiltMinutes).isEqualTo((NOW - RING_OLDEST) / MINUTE)
        assertThat(done.outcome.replayedEvents).isEqualTo(2)
        assertThat(done.outcome.rescored).isTrue()
        assertThat(done.outcome.salvaged.map { it.table }).isEqualTo(TableSalvager.ORDER)
        assertThat(done.outcome.salvaged.first { it.table == "journal" }.complete).isTrue()
        assertThat(recovery.pendingMarker.exists()).isFalse()
    }

    @Test
    fun withoutRingOrRescoreTheGapRunsToTheEndOfRecovery() = runTest {
        populateAndCorruptFirstTable()
        val recovery = recovery(ring = null, rescore = null)
        host.close()

        assertThat(recovery.recover()).isTrue()

        val done = recovery.status.value as RecoveryStatus.Done
        assertThat(done.outcome.replayed).isFalse()
        assertThat(done.outcome.rescored).isFalse()
        assertThat(done.outcome.rebuiltMinutes).isNull()
        assertThat(done.outcome.gapFromMs).isEqualTo(T0)
        assertThat(done.outcome.gapToMs).isEqualTo(NOW)
    }

    @Test
    fun aDatabaseThatCannotCloseDefersRecoveryAndKeepsTheFile() = runTest {
        populateAndCorruptFirstTable()
        host.closable = false
        val recovery = recovery(ring = null)

        assertThat(recovery.recover()).isFalse()

        assertThat(recovery.status.value).isEqualTo(RecoveryStatus.Deferred)
        assertThat(host.databaseFile.exists()).isTrue()
        assertThat(recovery.pendingMarker.exists()).isTrue()

        host.closable = true
        assertThat(recovery.recoverPending()).isTrue()
        assertThat(recovery.pendingMarker.exists()).isFalse()
    }

    @Test
    fun afterAFailedOpenTheNextStartSalvagesTheFirstRotatedFile() = runTest {
        populateAndCorruptFirstTable()
        host.openFailures = 1
        val first = recovery(ring = null)

        assertThat(first.recover()).isFalse()
        assertThat(first.status.value).isEqualTo(RecoveryStatus.Failed(StoreRecovery.REASON_OPEN))
        val recorded = first.pendingMarker.readText()
        assertThat(recorded).startsWith(StoreKeys.DATABASE_NAME + CorruptFileRotator.CORRUPT_MARK)

        // The next process: the store makes a fresh, empty database at the main path first.
        host.open()
        host.close()
        val next = recovery(ring = null)

        assertThat(next.recoverPending()).isTrue()
        assertThat(column(host.open(), "SELECT txn_id FROM journal ORDER BY txn_id"))
            .containsExactly("t1", "t2", "t3")
            .inOrder()
        assertThat((next.status.value as RecoveryStatus.Done).outcome.corruptFileName).isEqualTo(recorded)
        assertThat(next.pendingMarker.exists()).isFalse()
    }

    @Test
    fun withoutAMainFileARecordedRecoveryDoesNotRotateAgain() = runTest {
        populateAndCorruptFirstTable()
        host.openFailures = 1
        assertThat(recovery(ring = null).recover()).isFalse()
        val dir = checkNotNull(host.databaseFile.parentFile)
        fun rotatedMainFiles() = dir.listFiles().orEmpty().count {
            it.name.startsWith(StoreKeys.DATABASE_NAME + CorruptFileRotator.CORRUPT_MARK) &&
                !it.name.endsWith("-wal") && !it.name.endsWith("-shm") && !it.name.endsWith("-journal")
        }
        assertThat(rotatedMainFiles()).isEqualTo(1)

        assertThat(recovery(ring = null).recoverPending()).isTrue()

        assertThat(rotatedMainFiles()).isEqualTo(1)
        assertThat(count(host.open(), "backups")).isEqualTo(1)
    }

    @Test
    fun aTemporaryErrorDoesNotStartRecovery() = runTest {
        val recovery = recovery(ring = null)

        assertThat(recovery.onError(IOException("disk full"))).isFalse()
        assertThat(recovery.status.value).isEqualTo(RecoveryStatus.Idle)
    }

    @Test
    fun recoveryStopsAfterTheLastAttempt() = runTest {
        val recovery = recovery(ring = null)
        repeat(StoreRecovery.MAX_ATTEMPTS) {
            host.open()
            host.close()
            assertThat(recovery.recover()).isTrue()
        }

        assertThat(recovery.recover()).isFalse()
    }

    private fun TestScope.recovery(
        ring: RingReplay?,
        rescore: RescoreRequest? = RescoreRequest { from, to -> rescored += from to to },
    ) = StoreRecovery(
        host = host,
        opener = FrameworkSalvageOpener(context),
        writer = writer,
        health = sink,
        replay = ring,
        rescore = rescore,
        dispatcher = UnconfinedTestDispatcher(testScheduler),
        nowMs = { NOW },
    )

    /**
     * Fills the database, checkpoints and closes it, then overwrites the root page of the first table.
     * Returns that table.
     */
    private suspend fun populateAndCorruptFirstTable(): String {
        val db = host.open()
        db.execSQL("INSERT INTO sims (id, iccid_hash, slot, chip_color, first_seen_ms, last_seen_ms) VALUES (1, 'hash-sim-1', 0, 'sim_a', 0, 0)")
        for (txn in listOf("t1", "t2", "t3")) {
            db.execSQL(
                "INSERT INTO journal (txn_id, feature_id, action_id, mechanism, target, state, `trigger`, " +
                    "begun_ms) VALUES (?, 'block_2g', 'apply', 'qmi', 'nas', 'committed', 'user', ?)",
                arrayOf<Any?>(txn, T0),
            )
        }
        db.execSQL(
            "INSERT INTO backups (partition, sha256, size_bytes, ts_ms, location) " +
                "VALUES ('modemst1', 'aa', 10, ?, 'b1')",
            arrayOf<Any?>(T0),
        )
        db.execSQL("INSERT INTO policy_state (sim_id, level, updated_ms) VALUES (0, 'guard', ?)", arrayOf<Any?>(T0))
        db.execSQL(
            "INSERT INTO baselines (sim_id, plmn, metric, bin, stats, learning_state, learning_days, updated_ms) " +
                "VALUES (1, '00101', 'si_rereads_per_hour', 0, x'00', 'learning', 2, ?)",
            arrayOf<Any?>(T0),
        )
        db.execSQL(
            "INSERT INTO incidents (id, kind, verdict, verdict_max, verdict_pre_gate, state, signature_hash, " +
                "opened_ms, last_ms, rule_version) VALUES (1, 'forced_2g', 2, 2, 2, 'open', 'sig', ?, ?, '1')",
            arrayOf<Any?>(T0, T0),
        )
        db.execSQL("INSERT INTO incident_sims (incident_id, sim_id) VALUES (1, 1)")
        db.execSQL(
            "INSERT INTO findings (id, incident_id, analyzer_id, analyzer_version, analyzer_origin, signal_id, " +
                "severity, strength, reason_key, ts_ms, gates_evaluated) " +
                "VALUES (1, 1, 'network_downgrade', 1, 'builtin', 's', 'HIGH', 'strong', 'r', ?, '[]')",
            arrayOf<Any?>(T0),
        )
        db.execSQL("INSERT INTO finding_evidence (finding_id, event_id, seq) VALUES (1, 1, 1)")
        for (i in 0 until OLD_EVENTS) insertEvent(db, event(seq = i.toLong(), tsMs = T0 + i * 1_000L))
        // The first table root page. Page 2 is not always a table: with auto_vacuum (the Android
        // default) page 2 is a pointer-map page.
        val (firstTable, rootPage) = db.query(
            "SELECT name, rootpage FROM sqlite_master WHERE type = 'table' AND rootpage > 1 ORDER BY rootpage LIMIT 1",
        ).use { cursor ->
            check(cursor.moveToFirst()) { "No table in the database" }
            cursor.getString(0) to cursor.getLong(1)
        }
        val pageSize = db.query("PRAGMA page_size").use { it.moveToFirst(); it.getLong(0) }
        db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        host.close()
        RandomAccessFile(host.databaseFile, "rw").use { file ->
            file.seek((rootPage - 1) * pageSize)
            file.write(ByteArray(pageSize.toInt()) { 0xFF.toByte() })
        }
        return firstTable
    }

    private fun count(db: SupportSQLiteDatabase, table: String): Long =
        db.query("SELECT COUNT(*) FROM `$table`").use { it.moveToFirst(); it.getLong(0) }

    private fun column(db: SupportSQLiteDatabase, sql: String): List<String> =
        db.query(sql).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    private fun event(seq: Long, tsMs: Long) = EventRow(
        bootId = "boot-a",
        source = 1,
        seq = seq,
        tsElapsedNs = seq,
        tsMs = tsMs,
        confidence = 1,
        backend = "qualcomm",
        type = 1,
        schemaVersion = 1,
        payload = Blob.of(ByteArray(EVENT_BYTES) { seq.toByte() }),
    )

    private fun insertEvent(db: SupportSQLiteDatabase, row: EventRow) {
        db.execSQL(
            "INSERT OR IGNORE INTO events (boot_id, source, seq, ts_elapsed_ns, ts_ms, confidence, backend, type, " +
                "schema_version, payload) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                row.bootId, row.source, row.seq, row.tsElapsedNs, row.tsMs, row.confidence, row.backend, row.type,
                row.schemaVersion, row.payload.toByteArray(),
            ),
        )
    }

    /** Opens a new database instance for each open, like a process restart. */
    private inner class FileHost : RecoveryHost {
        var current: NightJarDatabase? = null
        var closable = true
        var openFailures = 0

        override val databaseFile: File = context.getDatabasePath(StoreKeys.DATABASE_NAME)

        // The helper wraps the callback with the store's configure callback itself.
        private val factory = SupportSQLiteOpenHelper.Factory { configuration ->
            KeyedOpenHelper(configuration, sink) { keyed ->
                FrameworkSQLiteOpenHelperFactory().create(keyed) to ByteArray(0)
            }
        }

        override suspend fun close(): Boolean {
            if (!closable) return false
            current?.close()
            current = null
            return true
        }

        override suspend fun open(): SupportSQLiteDatabase {
            if (openFailures > 0) {
                openFailures--
                throw IllegalStateException("The disk is full")
            }
            val db = current ?: NightJarDatabase.build(context, factory) { NOW }.also { current = it }
            return db.openHelper.writableDatabase
        }

        override suspend fun refresh() = Unit
    }

    /** Keeps rows queued until a flush, then writes them to the open database. */
    private inner class QueueWriter : BatchingWriter {
        private val rows = ArrayDeque<EventRow>()

        override fun offer(row: QueuedRow): Boolean {
            rows += (row as QueuedRow.Event).row
            return true
        }

        override suspend fun flush() {
            val db = host.open()
            while (rows.isNotEmpty()) insertEvent(db, rows.removeFirst())
        }

        override val queued: Int get() = rows.size

        override val drops: Flow<DroppedInterval> = emptyFlow()
    }

    private class FakeRing(private val events: List<EventRow>) : RingReplay {
        override suspend fun replayAll(sink: suspend (List<EventRow>) -> Unit): RingReplayResult {
            events.chunked(1).forEach { sink(it) }
            return RingReplayResult(events.size.toLong(), events.minOfOrNull { it.tsMs }, missing = 0)
        }
    }

    /** Opens a corrupt file with the platform SQLite. The callback never deletes the file. */
    private class FrameworkSalvageOpener(private val context: Context) : SalvageOpener {
        override fun <T> read(file: File, block: (SupportSQLiteDatabase) -> T): T {
            val callback = object : SupportSQLiteOpenHelper.Callback(NightJarDatabase.VERSION) {
                override fun onCreate(db: SupportSQLiteDatabase) = Unit
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                override fun onCorruption(db: SupportSQLiteDatabase) = Unit
            }
            val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(file.absolutePath)
                .callback(callback)
                .build()
            val helper = FrameworkSQLiteOpenHelperFactory().create(configuration)
            helper.setWriteAheadLoggingEnabled(true)
            return helper.use { block(it.readableDatabase) }
        }
    }

    private companion object {
        const val MINUTE = 60_000L
        const val T0 = 1_795_338_000_000L
        const val NOW = T0 + 6 * 60 * MINUTE
        const val RING_OLDEST = NOW - 45 * MINUTE
        const val OLD_EVENTS = 200
        const val EVENT_BYTES = 200
    }
}
