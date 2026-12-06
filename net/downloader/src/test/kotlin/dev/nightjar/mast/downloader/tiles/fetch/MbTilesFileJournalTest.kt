package dev.nightjar.mast.downloader.tiles.fetch

import android.database.sqlite.SQLiteDatabase
import dev.nightjar.mast.downloader.tiles.plan.TileCoord
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@RunWith(RobolectricTestRunner::class)
class MbTilesFileJournalTest {

    private fun journalMode(file: File): String {
        val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
        return try {
            db.rawQuery("PRAGMA journal_mode", null).use { it.moveToFirst(); it.getString(0) }
        } finally {
            db.close()
        }
    }

    @Test
    fun `an open box is in write-ahead mode`() {
        val dir = Files.createTempDirectory("mbt").toFile()
        val file = File(dir, "box.mbtiles")
        MbTilesFile.open(file).use {
            it.put(TileCoord(1, 0, 0), byteArrayOf(1, 2, 3))
            assertEquals("wal", journalMode(file))
        }
        dir.deleteRecursively()
    }

    @Test
    fun `a closed box is back in rollback journal mode with no log files`() {
        val dir = Files.createTempDirectory("mbt").toFile()
        val file = File(dir, "box.mbtiles")
        MbTilesFile.open(file).use { it.put(TileCoord(1, 0, 0), byteArrayOf(1, 2, 3)) }
        assertEquals("delete", journalMode(file))
        MbTilesFile.companions(file).forEach { assertFalse(it.exists(), "${it.name} must not remain") }
        dir.deleteRecursively()
    }
}
