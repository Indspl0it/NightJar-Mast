package dev.nightjar.mast.recorder.budget

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * A [RecorderStorage] on a real SQLite file of the device, for the fill test. Each recorder
 * table holds rows of (time, pinned flag, payload). The bytes of a row are its payload length
 * plus [ROW_OVERHEAD_BYTES], so the numbers stay exact and the test can check them.
 *
 * Only the test uses it. The app binds the real store.
 */
internal class SqliteRecorderStorage(private val file: File) : AutoCloseable {
    private val db: SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(file, null)

    init {
        for (table in ALL_TABLES) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $table (" +
                    "id INTEGER PRIMARY KEY, ts_ms INTEGER NOT NULL, pinned INTEGER NOT NULL, payload BLOB NOT NULL)",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS ${table}_ts ON $table (pinned, ts_ms)")
        }
    }

    /** The port the budget uses. */
    val port: RecorderStorage = object : RecorderStorage {
        override suspend fun usage(tables: List<String>): StorageUsage = this@SqliteRecorderStorage.usage(tables)

        override suspend fun deleteOldestUnpinned(tables: List<String>, bytesToFree: Long): Long =
            this@SqliteRecorderStorage.deleteOldestUnpinned(tables, bytesToFree)

        override suspend fun pinnedBytes(): Long = this@SqliteRecorderStorage.pinnedBytes()
    }

    /** The bytes of the pinned rows of every table. */
    fun pinnedBytes(): Long {
        var bytes = 0L
        for (table in ALL_TABLES) {
            db.rawQuery(
                "SELECT COALESCE(SUM(LENGTH(payload) + $ROW_OVERHEAD_BYTES), 0) FROM $table WHERE pinned = 1",
                null,
            ).use { c -> if (c.moveToFirst()) bytes += c.getLong(0) }
        }
        return bytes
    }

    /** Inserts [count] rows of [payloadBytes] into [table], times from [firstTsMs] one ms apart. */
    fun fill(table: String, count: Int, payloadBytes: Int, firstTsMs: Long, pinned: Boolean) {
        require(table in ALL_TABLES) { "Not a recorder table: $table" }
        require(count >= 0 && payloadBytes > 0) { "Bad fill: $count rows of $payloadBytes bytes" }
        val payload = ByteArray(payloadBytes) { (it % 251).toByte() }
        db.beginTransaction()
        try {
            val values = ContentValues(3)
            for (i in 0 until count) {
                values.clear()
                values.put("ts_ms", firstTsMs + i)
                values.put("pinned", if (pinned) 1 else 0)
                values.put("payload", payload)
                db.insertOrThrow(table, null, values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Row counts and time bounds of the pinned or unpinned rows of [tables]. */
    fun rows(tables: List<String>, pinned: Boolean): RowSummary {
        var count = 0L
        var minTs: Long? = null
        var maxTs: Long? = null
        for (table in tables) {
            db.rawQuery(
                "SELECT COUNT(*), MIN(ts_ms), MAX(ts_ms) FROM $table WHERE pinned = ?",
                arrayOf(if (pinned) "1" else "0"),
            ).use { c ->
                if (c.moveToFirst()) {
                    count += c.getLong(0)
                    if (!c.isNull(1)) minTs = minOf(minTs ?: Long.MAX_VALUE, c.getLong(1))
                    if (!c.isNull(2)) maxTs = maxOf(maxTs ?: Long.MIN_VALUE, c.getLong(2))
                }
            }
        }
        return RowSummary(count, minTs, maxTs)
    }

    private fun usage(tables: List<String>): StorageUsage {
        var bytes = 0L
        var oldest: Long? = null
        for (table in tables) {
            db.rawQuery(
                "SELECT COALESCE(SUM(LENGTH(payload) + $ROW_OVERHEAD_BYTES), 0), MIN(ts_ms) FROM $table",
                null,
            ).use { c ->
                if (c.moveToFirst()) {
                    bytes += c.getLong(0)
                    if (!c.isNull(1)) oldest = minOf(oldest ?: Long.MAX_VALUE, c.getLong(1))
                }
            }
        }
        return StorageUsage(bytes, oldest)
    }

    /**
     * Deletes unpinned rows, oldest first over all [tables], until at least [bytesToFree] bytes
     * are free or no unpinned row is left. Returns the bytes freed.
     */
    private fun deleteOldestUnpinned(tables: List<String>, bytesToFree: Long): Long {
        if (bytesToFree <= 0L || tables.isEmpty()) return 0L
        val union = tables.joinToString(" UNION ALL ") { table ->
            "SELECT '$table' AS t, id, ts_ms, LENGTH(payload) + $ROW_OVERHEAD_BYTES AS size " +
                "FROM $table WHERE pinned = 0"
        }
        var freed = 0L
        db.beginTransaction()
        try {
            while (freed < bytesToFree) {
                val batch = ArrayList<Triple<String, Long, Long>>(BATCH)
                db.rawQuery("SELECT t, id, size FROM ($union) ORDER BY ts_ms, t, id LIMIT $BATCH", null).use { c ->
                    while (c.moveToNext()) batch += Triple(c.getString(0), c.getLong(1), c.getLong(2))
                }
                if (batch.isEmpty()) break
                for ((table, id, size) in batch) {
                    if (freed >= bytesToFree) break
                    db.delete(table, "id = ?", arrayOf(id.toString()))
                    freed += size
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return freed
    }

    override fun close() {
        db.close()
        SQLiteDatabase.deleteDatabase(file)
    }

    /** The rows that [rows] counted. Times are null when there is no row. */
    data class RowSummary(val count: Long, val minTsMs: Long?, val maxTsMs: Long?)

    companion object {
        /** The bytes counted for each row besides its payload. */
        const val ROW_OVERHEAD_BYTES: Long = 64L

        private const val BATCH = 512

        /** Every table of every recorder category. */
        val ALL_TABLES: List<String> = RecorderCategory.entries.flatMap { it.tables }.distinct()
    }
}
