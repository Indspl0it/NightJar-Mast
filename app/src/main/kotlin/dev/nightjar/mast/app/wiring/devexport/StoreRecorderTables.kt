package dev.nightjar.mast.app.wiring.devexport

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import dev.nightjar.mast.recorder.devexport.RecorderTables
import dev.nightjar.mast.recorder.devexport.RedactionCounts
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import dev.nightjar.mast.store.size.RecorderTables as StoreTables

/** Runs one read query on the encrypted store. The app binds it to the store's open helper. */
fun interface StoreQuery {
    /** The rows of [sql] with [args] bound. The caller closes the cursor. */
    fun query(sql: String, args: Array<Any>): Cursor
}

/**
 * The recorder tables of the encrypted store, copied into a plaintext SQLite file for the developer
 * export.
 *
 * The copy:
 * - Takes every recorder table of the store size rules, plus `raw_frames` and `monitoring_gaps`,
 *   with the rows whose time is in the range (both ends included). A table that the store does not
 *   have is left out.
 * - Adds `sim_slots` (SIM row id and the slot that the SIM holds now) from the `sims` table, so a
 *   replay on a PC places each event on its SIM as the phone does. No other SIM column is copied:
 *   the ICCID hash and tail stay on the phone.
 * - Makes each table from the store's own `CREATE TABLE` text, so the columns and types stay the
 *   same. Indexes are not copied. Foreign keys are off in the copy.
 * - Reads row by row and writes in transactions of [CHUNK_ROWS] rows. At most [MAX_ROWS_PER_TABLE]
 *   rows of one table are copied; the count shows how many were.
 * - Never opens the store for writing and never attaches the plaintext file to it.
 *
 * The redaction:
 * - Always deletes the `raw_frames` rows flagged as identifier-bearing (SIM card content).
 * - With masking on, masks each text or blob value that looks like an IMSI, IMEI, ICCID or MSISDN
 *   (see [PlainIdentifierMask]).
 * - Turns on secure delete and runs VACUUM at the end, so no old value stays in a free page of the
 *   file.
 *
 * @param store reads the encrypted store.
 * @param io the dispatcher for the file and database work.
 */
class StoreRecorderTables(
    private val store: StoreQuery,
    private val io: CoroutineDispatcher,
) : RecorderTables {

    override suspend fun copyPlain(target: File, fromMs: Long, toMs: Long): Map<String, Long> = withContext(io) {
        if (target.exists()) throw IOException("The plaintext copy already exists.")
        val plain = open(target, create = true)
        try {
            pragma(plain, "PRAGMA journal_mode = DELETE")
            val copied = LinkedHashMap<String, Long>()
            for ((table, timeColumn) in TABLES) {
                currentCoroutineContext().ensureActive()
                val create = createSql(table) ?: continue
                val columns = columns(table)
                if (columns.isEmpty()) continue
                exec(plain, create)
                copied[table] = copyRows(plain, table, timeColumn, columns, fromMs, toMs)
            }
            currentCoroutineContext().ensureActive()
            copySimSlots(plain)?.let { copied[SIM_SLOTS] = it }
            copied
        } finally {
            plain.close()
        }
    }

    override suspend fun redact(target: File, maskIdentifiers: Boolean): RedactionCounts = withContext(io) {
        if (!target.isFile) throw IOException("The plaintext copy is missing.")
        val plain = open(target, create = false)
        try {
            pragma(plain, "PRAGMA secure_delete = ON")
            val tables = plainTables(plain)
            val removed = if (RAW_FRAMES in tables) {
                write { plain.delete(RAW_FRAMES, "$IDENTIFIER_BEARING = 1", null).toLong() }
            } else {
                0L
            }
            var masked = 0L
            if (maskIdentifiers) {
                for (table in tables) {
                    currentCoroutineContext().ensureActive()
                    masked += write { maskTable(plain, table) }
                }
            }
            exec(plain, "VACUUM")
            RedactionCounts(maskedValues = masked, removedFrames = removed)
        } finally {
            plain.close()
        }
    }

    /**
     * Writes `sim_slots` from the store's `sims` table: the SIM row id and its slot now, null for a
     * removed SIM. Returns the row count, or null when the store has no `sims` table.
     */
    private fun copySimSlots(plain: SQLiteDatabase): Long? {
        if (createSql(SIMS) == null) return null
        exec(plain, "CREATE TABLE `$SIM_SLOTS` (`id` INTEGER PRIMARY KEY NOT NULL, `slot` INTEGER)")
        val insert = plain.compileStatement("INSERT INTO `$SIM_SLOTS` (`id`, `slot`) VALUES (?, ?)")
        var copied = 0L
        insert.use { statement ->
            val cursor = read { store.query("SELECT `id`, `slot` FROM `$SIMS`", emptyArray()) }
            cursor.use {
                plain.beginTransaction()
                try {
                    while (copied < MAX_SIM_ROWS && read { cursor.moveToNext() }) {
                        statement.clearBindings()
                        statement.bindLong(1, cursor.getLong(0))
                        if (cursor.isNull(1)) statement.bindNull(2) else statement.bindLong(2, cursor.getLong(1))
                        write { statement.executeInsert() }
                        copied++
                    }
                    plain.setTransactionSuccessful()
                } finally {
                    plain.endTransaction()
                }
            }
        }
        return copied
    }

    private fun createSql(table: String): String? = read {
        store.query("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf<Any>(table)).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
    }

    private fun columns(table: String): List<String> = read {
        store.query("PRAGMA table_info(`$table`)", emptyArray()).use { cursor ->
            val name = cursor.getColumnIndexOrThrow("name")
            buildList { while (cursor.moveToNext()) add(cursor.getString(name)) }
        }
    }

    private suspend fun copyRows(
        plain: SQLiteDatabase,
        table: String,
        timeColumn: String,
        columns: List<String>,
        fromMs: Long,
        toMs: Long,
    ): Long {
        val list = columns.joinToString(", ") { "`$it`" }
        val insert = plain.compileStatement("INSERT INTO `$table` ($list) VALUES (${columns.joinToString(", ") { "?" }})")
        var copied = 0L
        insert.use { statement ->
            val cursor = read {
                store.query("SELECT $list FROM `$table` WHERE `$timeColumn` BETWEEN ? AND ?", arrayOf<Any>(fromMs, toMs))
            }
            cursor.use {
                var inChunk = 0
                plain.beginTransaction()
                try {
                    while (copied < MAX_ROWS_PER_TABLE && read { cursor.moveToNext() }) {
                        statement.clearBindings()
                        for (i in columns.indices) {
                            val index = i + 1
                            when (cursor.getType(i)) {
                                Cursor.FIELD_TYPE_NULL -> statement.bindNull(index)
                                Cursor.FIELD_TYPE_INTEGER -> statement.bindLong(index, cursor.getLong(i))
                                Cursor.FIELD_TYPE_FLOAT -> statement.bindDouble(index, cursor.getDouble(i))
                                Cursor.FIELD_TYPE_BLOB -> statement.bindBlob(index, cursor.getBlob(i))
                                else -> statement.bindString(index, cursor.getString(i))
                            }
                        }
                        write { statement.executeInsert() }
                        copied++
                        inChunk++
                        if (inChunk >= CHUNK_ROWS) {
                            plain.setTransactionSuccessful()
                            plain.endTransaction()
                            currentCoroutineContext().ensureActive()
                            plain.beginTransaction()
                            inChunk = 0
                        }
                    }
                    plain.setTransactionSuccessful()
                } finally {
                    plain.endTransaction()
                }
            }
        }
        return copied
    }

    /** Masks the identifier-like values of [table], page by page of row IDs. Returns the masked runs. */
    private fun maskTable(plain: SQLiteDatabase, table: String): Long {
        val columns = plainColumns(plain, table)
        if (columns.isEmpty()) return 0L
        val list = columns.joinToString(", ") { "`$it`" }
        var masked = 0L
        var after = Long.MIN_VALUE
        while (true) {
            val updates = ArrayList<Update>()
            var last: Long? = null
            plain.rawQuery(
                "SELECT rowid, $list FROM `$table` WHERE rowid > ? ORDER BY rowid LIMIT $PAGE_ROWS",
                arrayOf(after.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val rowId = cursor.getLong(0)
                    last = rowId
                    for (i in columns.indices) {
                        val at = i + 1
                        when (cursor.getType(at)) {
                            Cursor.FIELD_TYPE_STRING -> {
                                val (text, runs) = PlainIdentifierMask.maskText(cursor.getString(at))
                                if (runs > 0) {
                                    updates += Update(rowId, columns[i], text)
                                    masked += runs
                                }
                            }
                            Cursor.FIELD_TYPE_BLOB -> {
                                val bytes = cursor.getBlob(at)
                                val runs = PlainIdentifierMask.maskBytes(bytes)
                                if (runs > 0) {
                                    updates += Update(rowId, columns[i], bytes)
                                    masked += runs
                                }
                            }
                            else -> Unit
                        }
                    }
                }
            }
            if (updates.isNotEmpty()) {
                plain.beginTransaction()
                try {
                    for (update in updates) {
                        write {
                            plain.compileStatement("UPDATE `$table` SET `${update.column}` = ? WHERE rowid = ?").use { s ->
                                when (val value = update.value) {
                                    is String -> s.bindString(1, value)
                                    is ByteArray -> s.bindBlob(1, value)
                                }
                                s.bindLong(2, update.rowId)
                                s.executeUpdateDelete()
                            }
                        }
                    }
                    plain.setTransactionSuccessful()
                } finally {
                    plain.endTransaction()
                }
            }
            after = last ?: break
        }
        return masked
    }

    private class Update(val rowId: Long, val column: String, val value: Any)

    private fun plainTables(plain: SQLiteDatabase): List<String> =
        plain.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    private fun plainColumns(plain: SQLiteDatabase, table: String): List<String> =
        plain.rawQuery("PRAGMA table_info(`$table`)", null).use { cursor ->
            val name = cursor.getColumnIndexOrThrow("name")
            buildList { while (cursor.moveToNext()) add(cursor.getString(name)) }
        }

    private fun open(file: File, create: Boolean): SQLiteDatabase = write {
        val flags = if (create) SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY else SQLiteDatabase.OPEN_READWRITE
        SQLiteDatabase.openDatabase(file.path, null, flags)
    }

    private fun pragma(plain: SQLiteDatabase, sql: String) = write {
        plain.rawQuery(sql, null).use { it.moveToFirst() }
    }

    private fun exec(plain: SQLiteDatabase, sql: String) = write { plain.execSQL(sql) }

    /** Runs a read of the store. A store failure becomes an [IOException] with a fixed text. */
    private inline fun <T> read(block: () -> T): T = try {
        block()
    } catch (e: SQLiteException) {
        throw IOException("The store cannot be read.", e)
    } catch (e: IllegalStateException) {
        throw IOException("The store cannot be read.", e)
    }

    /** Runs a write of the plaintext copy. A failure (for example a full disk) becomes an [IOException]. */
    private inline fun <T> write(block: () -> T): T = try {
        block()
    } catch (e: SQLiteException) {
        throw IOException("The plaintext copy cannot be written.", e)
    }

    companion object {
        /** The rows of one transaction of the copy. */
        const val CHUNK_ROWS: Int = 2_000

        /** The most rows copied from one table. */
        const val MAX_ROWS_PER_TABLE: Long = 5_000_000L

        private const val PAGE_ROWS = 500
        private const val RAW_FRAMES = "raw_frames"
        private const val MONITORING_GAPS = "monitoring_gaps"
        private const val SIMS = "sims"

        /** The SIM slot table of the copy, for the replay on a PC. */
        const val SIM_SLOTS: String = "sim_slots"

        /** The most SIM rows copied. A phone sees few SIMs; this only bounds a broken store. */
        const val MAX_SIM_ROWS: Long = 10_000L
        private const val IDENTIFIER_BEARING = "identifier_bearing"

        /** The copied tables with their time column. Only these names go into SQL. */
        val TABLES: List<Pair<String, String>> =
            StoreTables.ALL.map { it.name to it.timeColumn } + (RAW_FRAMES to "ts_ms") + (MONITORING_GAPS to "start_ms")
    }
}
