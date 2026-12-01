package dev.nightjar.mast.store.recovery

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.DroppedInterval
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.crypto.KeyedOpenHelper
import dev.nightjar.mast.store.crypto.StoreHealthSink
import dev.nightjar.mast.store.crypto.StoreKeys
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * A recovery that an earlier process deferred, at the next start: the database provider moves the
 * corrupt file aside before the database is built, and the recovery salvages it even when a
 * reader (a deep link) opened the fresh database first.
 *
 * The host works like the app's Room host: one database object per process, and [RecoveryHost.close]
 * returns false while that database is open. The databases use the platform SQLite without
 * encryption (Robolectric has no SQLCipher library), through the store's own open helper wrapper.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PreOpenRecoveryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val sink = StoreHealthSink { _, _ -> }
    private val host = RoomLikeHost()
    private val dbFile: File get() = host.databaseFile

    @Before
    fun setUp() {
        dbFile.parentFile?.mkdirs()
    }

    @After
    fun tearDown() {
        host.db?.close()
    }

    @Test
    fun aDeferredRecoveryRunsAtTheNextStartEvenWhenADeepLinkOpensTheDatabaseFirst() = runBlocking {
        writeOldProcessDatabase()
        // The earlier process found the corruption while the database was in use: an empty marker.
        assertThat(PendingRecoveryMarker.of(dbFile).createNewFile()).isTrue()

        // The next start: the database provider runs before the database object exists.
        assertThat(PreOpenRotation(dbFile, { NOW }).run()).isEqualTo(PreOpenRotation.Result.MOVED)
        val rotated = File(dbFile.parentFile, StoreKeys.DATABASE_NAME + CorruptFileRotator.CORRUPT_MARK + NOW)
        assertThat(rotated.isFile).isTrue()
        assertThat(PendingRecoveryMarker.recordedRotation(dbFile)).isEqualTo(rotated)

        // A deep link reads first: it opens the fresh database, which stays open.
        val opened = host.open()
        assertThat(count(opened, "journal")).isEqualTo(0)

        // The store start task runs the deferred recovery.
        val recovery = recovery()
        assertThat(recovery.recoverPending()).isTrue()

        // The open database now holds the salvaged rows; the moved file is kept; the marker is gone.
        assertThat(column(host.open(), "SELECT txn_id FROM journal ORDER BY txn_id"))
            .containsExactly("t1", "t2", "t3")
            .inOrder()
        assertThat(count(host.open(), "sims")).isEqualTo(1)
        assertThat(rotated.isFile).isTrue()
        assertThat(recovery.pendingMarker.exists()).isFalse()
        assertThat((recovery.status.value as RecoveryStatus.Done).outcome.corruptFileName).isEqualTo(rotated.name)
    }

    /**
     * Latch test: the deep link and the store start task run the pending recovery at the same time
     * on two threads. The deep link must wait until the salvage finished, so its read sees the
     * salvaged rows. Before this change the second caller returned at once and read the empty
     * database: the "deep link still waits" check below then fails.
     */
    @Test
    fun aReaderThatStartsDuringTheRecoveryWaitsForTheSalvage() {
        writeOldProcessDatabase()
        assertThat(PendingRecoveryMarker.of(dbFile).createNewFile()).isTrue()
        assertThat(PreOpenRotation(dbFile, { NOW }).run()).isEqualTo(PreOpenRotation.Result.MOVED)

        val salvageEntered = CountDownLatch(1)
        val releaseSalvage = CountDownLatch(1)
        val opener = object : SalvageOpener {
            private val inner = FrameworkSalvageOpener(context)
            override fun <T> read(file: File, block: (SupportSQLiteDatabase) -> T): T {
                salvageEntered.countDown()
                check(releaseSalvage.await(WAIT_S, TimeUnit.SECONDS)) { "The test never released the salvage" }
                return inner.read(file, block)
            }
        }
        val recovery = recovery(opener)

        val storeTask = Thread { runBlocking { recovery.recoverPending() } }
        storeTask.start()
        assertThat(salvageEntered.await(WAIT_S, TimeUnit.SECONDS)).isTrue()

        val readerDone = CountDownLatch(1)
        val readerRows = AtomicReference<Long?>(null)
        val deepLink = Thread {
            runBlocking {
                recovery.recoverPending()
                readerRows.set(count(host.open(), "journal"))
            }
            readerDone.countDown()
        }
        deepLink.start()

        // The deep link still waits while the salvage is held.
        assertThat(readerDone.await(HOLD_MS, TimeUnit.MILLISECONDS)).isFalse()

        releaseSalvage.countDown()
        assertThat(readerDone.await(WAIT_S, TimeUnit.SECONDS)).isTrue()
        storeTask.join(TimeUnit.SECONDS.toMillis(WAIT_S))
        assertThat(readerRows.get()).isEqualTo(3L)
        assertThat(recovery.pendingMarker.exists()).isFalse()
    }

    @Test
    fun aRecordedMoveWithACorruptClosedMainFileMovesThatFileAsideToo() = runBlocking {
        writeOldProcessDatabase()
        assertThat(PendingRecoveryMarker.of(dbFile).createNewFile()).isTrue()
        assertThat(PreOpenRotation(dbFile, { NOW }).run()).isEqualTo(PreOpenRotation.Result.MOVED)
        // A newer main file that the first open finds corrupt.
        dbFile.writeText("not a database")
        host.openErrors += SQLiteDatabaseCorruptException("file is not a database")

        val recovery = recovery()
        assertThat(recovery.recoverPending()).isTrue()

        assertThat(rotatedMainFiles()).hasSize(2)
        assertThat(count(host.open(), "journal")).isEqualTo(3)
        assertThat(recovery.pendingMarker.exists()).isFalse()
    }

    @Test
    fun aRecordedMoveWithAnOpenErrorThatIsNotCorruptionKeepsTheMainFileAndTheMarker() = runBlocking {
        writeOldProcessDatabase()
        assertThat(PendingRecoveryMarker.of(dbFile).createNewFile()).isTrue()
        assertThat(PreOpenRotation(dbFile, { NOW }).run()).isEqualTo(PreOpenRotation.Result.MOVED)
        host.openErrors += IllegalStateException("The disk is full")

        val recovery = recovery()
        assertThat(recovery.recoverPending()).isFalse()

        assertThat(recovery.status.value).isEqualTo(RecoveryStatus.Failed(StoreRecovery.REASON_OPEN))
        assertThat(rotatedMainFiles()).hasSize(1)
        assertThat(PendingRecoveryMarker.recordedRotation(dbFile)).isNotNull()

        // The next try (the next start, or the watcher) salvages the recorded file.
        assertThat(recovery.recoverPending()).isTrue()
        assertThat(count(host.open(), "journal")).isEqualTo(3)
    }

    @Test
    fun aCorruptFileInUseWithoutARecordedMoveIsStillDeferred() = runBlocking {
        writeOldProcessDatabase()
        host.open()

        val recovery = recovery()
        assertThat(recovery.recover()).isFalse()

        assertThat(recovery.status.value).isEqualTo(RecoveryStatus.Deferred)
        assertThat(dbFile.isFile).isTrue()
        assertThat(recovery.pendingMarker.isFile).isTrue()
        assertThat(rotatedMainFiles()).isEmpty()
    }

    private fun recovery(opener: SalvageOpener = FrameworkSalvageOpener(context)) = StoreRecovery(
        host = host,
        opener = opener,
        writer = NoRowsWriter,
        health = sink,
        replay = null,
        rescore = null,
        dispatcher = Dispatchers.IO,
        nowMs = { NOW },
    )

    /** The database of the earlier process: a SIM and three journal rows, then closed. */
    private fun writeOldProcessDatabase() {
        val old = NightJarDatabase.build(context, factory) { NOW }
        try {
            val db = old.openHelper.writableDatabase
            db.execSQL(
                "INSERT INTO sims (id, iccid_hash, slot, chip_color, first_seen_ms, last_seen_ms) " +
                    "VALUES (1, 'hash-sim-1', 0, 'sim_a', 0, 0)",
            )
            for (txn in listOf("t1", "t2", "t3")) {
                db.execSQL(
                    "INSERT INTO journal (txn_id, feature_id, action_id, mechanism, target, state, `trigger`, " +
                        "begun_ms) VALUES (?, 'block_2g', 'apply', 'qmi', 'nas', 'committed', 'user', ?)",
                    arrayOf<Any?>(txn, T0),
                )
            }
            db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        } finally {
            old.close()
        }
    }

    private fun rotatedMainFiles(): List<File> = checkNotNull(dbFile.parentFile).listFiles().orEmpty().filter {
        it.name.startsWith(StoreKeys.DATABASE_NAME + CorruptFileRotator.CORRUPT_MARK) &&
            CorruptFileRotator.SIDE_SUFFIXES.none { suffix -> it.name.endsWith(suffix) }
    }

    private fun count(db: SupportSQLiteDatabase, table: String): Long =
        db.query("SELECT COUNT(*) FROM `$table`").use { it.moveToFirst(); it.getLong(0) }

    private fun column(db: SupportSQLiteDatabase, sql: String): List<String> =
        db.query(sql).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    // The helper wraps the callback with the store's configure callback itself.
    private val factory = SupportSQLiteOpenHelper.Factory { configuration ->
        KeyedOpenHelper(configuration, sink) { keyed ->
            FrameworkSQLiteOpenHelperFactory().create(keyed) to ByteArray(0)
        }
    }

    /**
     * Like the app's Room host: one database object for the process. [close] is true only while
     * that object is not open, and [open] opens the same object again.
     */
    private inner class RoomLikeHost : RecoveryHost {
        @Volatile
        var db: NightJarDatabase? = null
        val openErrors = ArrayDeque<RuntimeException>()

        override val databaseFile: File = context.getDatabasePath(StoreKeys.DATABASE_NAME)

        override suspend fun close(): Boolean = db?.isOpen != true

        override suspend fun open(): SupportSQLiteDatabase {
            val current = synchronized(this) {
                openErrors.removeFirstOrNull()?.let { throw it }
                db ?: NightJarDatabase.build(context, factory) { NOW }.also { db = it }
            }
            return current.openHelper.writableDatabase
        }

        override suspend fun refresh() = Unit
    }

    /** Ring replay is not bound in these tests, so no row ever reaches the writer. */
    private object NoRowsWriter : BatchingWriter {
        override fun offer(row: QueuedRow): Boolean = true
        override suspend fun flush() = Unit
        override val queued: Int = 0
        override val drops: Flow<DroppedInterval> = emptyFlow()
    }

    /** Opens a moved file with the platform SQLite. The callback never deletes the file. */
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
        const val T0 = 1_795_338_000_000L
        const val NOW = T0 + 60_000L
        const val WAIT_S = 20L
        const val HOLD_MS = 500L
    }
}
