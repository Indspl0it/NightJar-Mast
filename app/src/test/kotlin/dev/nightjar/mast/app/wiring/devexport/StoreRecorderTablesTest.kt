package dev.nightjar.mast.app.wiring.devexport

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import dev.nightjar.mast.recorder.devexport.RedactionCounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class StoreRecorderTablesTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var source: SQLiteDatabase
    private lateinit var target: File

    @Before
    fun setUp() {
        source = SQLiteDatabase.openOrCreateDatabase(File(folder.root, "store.db"), null)
        source.execSQL("CREATE TABLE IF NOT EXISTS `cell_samples` (`id` INTEGER PRIMARY KEY, `ts_ms` INTEGER NOT NULL, `note` TEXT)")
        source.execSQL("CREATE TABLE IF NOT EXISTS `events` (`id` INTEGER PRIMARY KEY, `ts_ms` INTEGER NOT NULL, `body` BLOB)")
        source.execSQL(
            "CREATE TABLE IF NOT EXISTS `raw_frames` (`id` INTEGER PRIMARY KEY, `ts_ms` INTEGER NOT NULL, " +
                "`identifier_bearing` INTEGER NOT NULL DEFAULT 0, `bytes` BLOB)",
        )
        source.execSQL("CREATE TABLE IF NOT EXISTS `pins` (`id` INTEGER PRIMARY KEY, `ts_ms` INTEGER NOT NULL)")
        for (ts in listOf(999L, 1_000L, 1_500L, 2_000L, 2_001L)) sample(ts, "at $ts")
        sample(1_200, "seen $IMSI")
        source.insert("events", null, ContentValues().apply { put("ts_ms", 1_100L); put("body", byteArrayOf(1) + IMSI.toByteArray() + byteArrayOf(2)) })
        frame(1_300, bearing = true, bytes = IMSI.toByteArray())
        frame(1_400, bearing = false, bytes = byteArrayOf(7, 8))
        source.insert("pins", null, ContentValues().apply { put("ts_ms", 1_500L) })
        target = File(folder.root, "plain.sqlite")
    }

    @After
    fun tearDown() {
        source.close()
    }

    private fun sample(ts: Long, note: String) {
        source.insert("cell_samples", null, ContentValues().apply { put("ts_ms", ts); put("note", note) })
    }

    private fun frame(ts: Long, bearing: Boolean, bytes: ByteArray) {
        source.insert(
            "raw_frames",
            null,
            ContentValues().apply { put("ts_ms", ts); put("identifier_bearing", if (bearing) 1 else 0); put("bytes", bytes) },
        )
    }

    private fun tables(store: StoreQuery = StoreQuery { sql, args -> source.rawQuery(sql, args.map { it.toString() }.toTypedArray()) }) =
        StoreRecorderTables(store, Dispatchers.Unconfined)

    private fun count(table: String): Long = SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery("SELECT COUNT(*) FROM `$table`", null).use { it.moveToFirst(); it.getLong(0) }
    }

    private fun notes(): List<String> = SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery("SELECT note FROM cell_samples ORDER BY ts_ms", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    }

    private fun fileHolds(text: String): Boolean {
        val needle = text.toByteArray()
        val bytes = target.readBytes()
        return (0..bytes.size - needle.size).any { i -> needle.indices.all { bytes[i + it] == needle[it] } }
    }

    @Test
    fun theCopyHoldsTheRecorderRowsOfTheRangeWithBothEndsIncluded() = runTest {
        val copied = tables().copyPlain(target, 1_000, 2_000)

        assertEquals(mapOf("cell_samples" to 4L, "events" to 1L, "raw_frames" to 2L), copied)
        assertEquals(listOf("at 1000", "seen $IMSI", "at 1500", "at 2000"), notes())
        assertFalse(
            SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT name FROM sqlite_master WHERE name = 'pins'", null).use { it.moveToFirst() }
            },
            "A table that is not a recorder table is not copied.",
        )
    }

    @Test
    fun theDefaultRedactionMasksIdentifiersAndRemovesSimFramesAndNoOldValueStaysInTheFile() = runTest {
        val t = tables()
        t.copyPlain(target, 1_000, 2_000)

        val counts = t.redact(target, maskIdentifiers = true)

        assertEquals(RedactionCounts(maskedValues = 2, removedFrames = 1), counts)
        assertEquals(1L, count("raw_frames"))
        assertEquals("seen ***********0001", notes()[1])
        assertFalse(fileHolds(IMSI), "Secure delete and VACUUM leave no old copy of the value.")
    }

    @Test
    fun anUnmaskedExportKeepsIdentifiersButStillRemovesSimFrames() = runTest {
        val t = tables()
        t.copyPlain(target, 1_000, 2_000)

        val counts = t.redact(target, maskIdentifiers = false)

        assertEquals(RedactionCounts(maskedValues = 0, removedFrames = 1), counts)
        assertEquals("seen $IMSI", notes()[1])
        assertEquals(1L, count("raw_frames"))
    }

    @Test
    fun anEmptyRangeGivesEmptyTables() = runTest {
        val t = tables()
        assertEquals(mapOf("cell_samples" to 0L, "events" to 0L, "raw_frames" to 0L), t.copyPlain(target, 5_000, 6_000))
        assertEquals(RedactionCounts(0, 0), t.redact(target, maskIdentifiers = true))
    }

    @Test
    fun anExistingTargetOrAMissingCopyIsAnIoError() = runTest {
        target.writeText("old")
        assertFailsWith<IOException> { tables().copyPlain(target, 0, 1) }
        assertTrue(target.readText() == "old", "An existing file is never replaced.")

        assertFailsWith<IOException> { tables().redact(File(folder.root, "missing.sqlite"), maskIdentifiers = true) }
    }

    @Test
    fun theSimSlotsAndTheGapsOfTheRangeAreCopiedWithoutTheIccidHash() = runTest {
        source.execSQL(
            "CREATE TABLE IF NOT EXISTS `sims` (`id` INTEGER PRIMARY KEY, `iccid_hash` TEXT NOT NULL, `slot` INTEGER)",
        )
        source.execSQL("INSERT INTO `sims` (`id`, `iccid_hash`, `slot`) VALUES (1, '$ICCID_HASH', 0), (2, 'ffeedd', NULL)")
        source.execSQL(
            "CREATE TABLE IF NOT EXISTS `monitoring_gaps` (`id` INTEGER PRIMARY KEY, `start_ms` INTEGER NOT NULL, " +
                "`end_ms` INTEGER, `cause` TEXT NOT NULL, `sim_id` INTEGER)",
        )
        source.execSQL("INSERT INTO `monitoring_gaps` (`start_ms`, `end_ms`, `cause`, `sim_id`) VALUES (1200, 1300, 'reboot', NULL), (500, 600, 'reboot', 1)")

        val copied = tables().copyPlain(target, 1_000, 2_000)

        assertEquals(2L, copied["sim_slots"])
        assertEquals(1L, copied["monitoring_gaps"])
        val slots = SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT id, slot FROM sim_slots ORDER BY id", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getLong(0) to (if (c.isNull(1)) null else c.getLong(1))) }
            }
        }
        assertEquals(listOf(1L to 0L, 2L to null), slots)
        assertFalse(fileHolds(ICCID_HASH), "The ICCID hash stays on the phone.")
    }

    @Test
    fun aStoreReadFailureIsAnIoError() = runTest {
        val failing = tables(StoreQuery { _, _ -> throw SQLiteException("file is not a database") })
        assertFailsWith<IOException> { failing.copyPlain(target, 0, 1) }
    }

    private companion object {
        const val IMSI = "001010000000001"
        const val ICCID_HASH = "a1b2c3d4e5f6a7b8"
    }
}
