package dev.nightjar.mast.downloader.tiles.fetch

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import dev.nightjar.mast.downloader.tiles.plan.TileCoord
import java.io.Closeable
import java.io.File

/** Where the fetch job keeps the tiles of one box. */
public interface TileSink : Closeable {
    /** True when the tile is already stored. The fetch job skips it on resume. */
    public fun has(tile: TileCoord): Boolean

    /** Stores the tile. A tile that is already stored is replaced. */
    public fun put(tile: TileCoord, data: ByteArray)

    /** Sets one metadata value. A value that is already set is replaced. */
    public fun putMetadata(name: String, value: String)

    /** Number of stored tiles. */
    public fun tileCount(): Int

    /**
     * Moves every stored tile into the main file, so the main file alone holds the box. The fetch
     * job calls it before it reads the size and the hash of the file.
     */
    public fun checkpoint() {}
}

/**
 * One MBTiles 1.3 file: the `metadata` and `tiles` tables. Rows use the TMS scheme, so the row
 * number counts from the south edge. The file holds map tiles and grid metadata only.
 *
 * The file uses write-ahead logging. The map reads a box that still downloads, with its own
 * read-only connection, while this class writes to it. In that mode a reader never blocks the
 * writer and the writer never blocks a reader, and a reader always sees whole tiles.
 */
public class MbTilesFile private constructor(private val db: SQLiteDatabase) : TileSink {

    override fun has(tile: TileCoord): Boolean = db.rawQuery(
        "SELECT 1 FROM tiles WHERE zoom_level = ? AND tile_column = ? AND tile_row = ? LIMIT 1",
        arrayOf(tile.z.toString(), tile.x.toString(), tmsRow(tile).toString()),
    ).use { it.moveToFirst() }

    override fun put(tile: TileCoord, data: ByteArray) {
        val values = ContentValues(TILE_COLUMNS).apply {
            put("zoom_level", tile.z)
            put("tile_column", tile.x)
            put("tile_row", tmsRow(tile))
            put("tile_data", data)
        }
        db.insertWithOnConflict("tiles", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun putMetadata(name: String, value: String) {
        val values = ContentValues(2).apply {
            put("name", name)
            put("value", value)
        }
        db.insertWithOnConflict("metadata", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun tileCount(): Int = db.rawQuery("SELECT COUNT(*) FROM tiles", null).use {
        if (it.moveToFirst()) it.getInt(0) else 0
    }

    /** The metadata value of [name], or null. */
    public fun metadata(name: String): String? =
        db.rawQuery("SELECT value FROM metadata WHERE name = ?", arrayOf(name)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    /** The stored bytes of [tile], or null. */
    public fun tile(tile: TileCoord): ByteArray? = db.rawQuery(
        "SELECT tile_data FROM tiles WHERE zoom_level = ? AND tile_column = ? AND tile_row = ?",
        arrayOf(tile.z.toString(), tile.x.toString(), tmsRow(tile).toString()),
    ).use { if (it.moveToFirst()) it.getBlob(0) else null }

    override fun checkpoint() {
        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
    }

    /**
     * Folds the log into the main file and switches the file back to the rollback journal, then
     * closes it. The map opens a finished box read-only, and a read-only open of a file that is in
     * write-ahead mode can fail when the log files are missing. Only a box that is still written
     * stays in write-ahead mode.
     */
    override fun close() {
        try {
            if (db.isOpen && !db.isReadOnly) {
                checkpoint()
                db.disableWriteAheadLogging()
                db.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() }
            }
        } finally {
            db.close()
        }
    }

    public companion object {
        private const val TILE_COLUMNS = 4

        /** Opens [file], or creates it with the MBTiles schema. The parent folder is created when missing. */
        public fun open(file: File): MbTilesFile {
            file.parentFile?.mkdirs()
            val db = SQLiteDatabase.openOrCreateDatabase(file, null)
            db.enableWriteAheadLogging()
            db.execSQL("CREATE TABLE IF NOT EXISTS metadata (name TEXT PRIMARY KEY, value TEXT)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS tiles (zoom_level INTEGER NOT NULL, tile_column INTEGER NOT NULL, " +
                    "tile_row INTEGER NOT NULL, tile_data BLOB NOT NULL)",
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS tile_index ON tiles (zoom_level, tile_column, tile_row)")
            return MbTilesFile(db)
        }

        /** The bytes of [file] and of its write-ahead log: the size of the stored tiles before a checkpoint. */
        public fun sizeOnDisk(file: File): Long = file.length() + File(file.path + WAL_SUFFIX).length()

        /** The files that go with a box file: the log, the shared memory file and the old journal. */
        public fun companions(file: File): List<File> =
            listOf(File(file.path + WAL_SUFFIX), File(file.path + SHM_SUFFIX), File(file.path + "-journal"))

        private const val WAL_SUFFIX = "-wal"
        private const val SHM_SUFFIX = "-shm"

        /** The TMS row of [tile]. MBTiles counts rows from the south; the XYZ scheme counts from the north. */
        internal fun tmsRow(tile: TileCoord): Int = (1 shl tile.z) - 1 - tile.y
    }
}
