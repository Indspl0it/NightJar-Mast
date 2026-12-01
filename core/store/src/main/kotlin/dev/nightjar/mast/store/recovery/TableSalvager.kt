package dev.nightjar.mast.store.recovery

import android.database.Cursor
import android.database.sqlite.SQLiteConstraintException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteStatement

/** What salvage got back from one table. */
data class TableSalvage(
    val table: String,
    /** Rows copied into the new database. */
    val copied: Long,
    /** Rows read but not copied, because they break a constraint of the new database. */
    val skipped: Long,
    /** True when the whole table was read. False when a corrupt page or a cap stopped the read. */
    val complete: Boolean,
)

/**
 * Copies the tables that the app cannot rebuild from a corrupt database into a fresh one.
 *
 * Rules:
 * - The order is [ORDER]: the enforcement journal first, because every restore depends on it, then
 *   the modem backups, the policy tables, the SIMs, the baselines, and the incidents with their
 *   children. Parents come before children, so foreign keys hold.
 * - The copy reads row by row, the way SQLite stores them. A corrupt page stops the read of that
 *   table only. The rows read before it stay copied, and the next table is still tried. This
 *   saves more than one `sqlcipher_export`, which stops at the first corrupt page of the database.
 * - A row that breaks a constraint of the new database (for example evidence that points to an
 *   event that is gone) is skipped and counted. Foreign keys stay on.
 * - Only the columns that both databases have are copied.
 * - The rows go in transactions of [CHUNK_ROWS] rows, and at most [MAX_ROWS_PER_TABLE] rows are
 *   read from one table.
 * - Every read failure of the source counts as a corrupt source. A failure of the new database
 *   (for example a full disk) is thrown.
 */
class TableSalvager {

    /** Copies every table of [ORDER] from [source] into [target]. */
    fun salvage(source: SupportSQLiteDatabase, target: SupportSQLiteDatabase): List<TableSalvage> =
        ORDER.map { table -> salvageTable(source, target, table) }

    /** The time of the oldest event in [source], or null when it cannot be read. */
    fun oldestEventMs(source: SupportSQLiteDatabase): Long? = try {
        source.query("SELECT MIN(ts_ms) FROM events").use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
        }
    } catch (e: RuntimeException) {
        null
    }

    private fun salvageTable(
        source: SupportSQLiteDatabase,
        target: SupportSQLiteDatabase,
        table: String,
    ): TableSalvage {
        val targetColumns = columns(target, table)
        val sourceColumns = try {
            columns(source, table)
        } catch (e: RuntimeException) {
            return TableSalvage(table, copied = 0, skipped = 0, complete = false)
        }
        val shared = targetColumns.filter { it in sourceColumns }
        if (shared.isEmpty()) {
            return TableSalvage(table, copied = 0, skipped = 0, complete = sourceColumns.isEmpty())
        }
        val list = shared.joinToString(", ") { "`$it`" }
        val insert = target.compileStatement(
            "INSERT INTO `$table` ($list) VALUES (${shared.joinToString(", ") { "?" }})",
        )
        var copied = 0L
        var skipped = 0L
        var complete = true
        insert.use { statement ->
            val cursor = try {
                source.query("SELECT $list FROM `$table`")
            } catch (e: RuntimeException) {
                return TableSalvage(table, copied = 0, skipped = 0, complete = false)
            }
            cursor.use {
                var inChunk = 0
                target.beginTransaction()
                try {
                    var read = 0L
                    while (true) {
                        val hasRow = try {
                            cursor.moveToNext()
                        } catch (e: RuntimeException) {
                            // A corrupt page of the source: keep what was read.
                            complete = false
                            false
                        }
                        if (!hasRow) break
                        if (read >= MAX_ROWS_PER_TABLE) {
                            complete = false
                            break
                        }
                        read++
                        if (copyRow(cursor, statement, shared.size)) copied++ else skipped++
                        inChunk++
                        if (inChunk >= CHUNK_ROWS) {
                            target.setTransactionSuccessful()
                            target.endTransaction()
                            target.beginTransaction()
                            inChunk = 0
                        }
                    }
                    target.setTransactionSuccessful()
                } finally {
                    target.endTransaction()
                }
            }
        }
        return TableSalvage(table, copied, skipped, complete)
    }

    /** Copies the current row. Returns false when the row breaks a constraint. */
    private fun copyRow(cursor: Cursor, statement: SupportSQLiteStatement, count: Int): Boolean {
        statement.clearBindings()
        for (i in 0 until count) {
            val index = i + 1
            when (cursor.getType(i)) {
                Cursor.FIELD_TYPE_NULL -> statement.bindNull(index)
                Cursor.FIELD_TYPE_INTEGER -> statement.bindLong(index, cursor.getLong(i))
                Cursor.FIELD_TYPE_FLOAT -> statement.bindDouble(index, cursor.getDouble(i))
                Cursor.FIELD_TYPE_BLOB -> statement.bindBlob(index, cursor.getBlob(i))
                else -> statement.bindString(index, cursor.getString(i))
            }
        }
        return try {
            statement.executeInsert()
            true
        } catch (e: SQLiteConstraintException) {
            false
        }
    }

    private fun columns(db: SupportSQLiteDatabase, table: String): List<String> =
        db.query("PRAGMA table_info(`$table`)").use { cursor ->
            val name = cursor.getColumnIndexOrThrow("name")
            buildList { while (cursor.moveToNext()) add(cursor.getString(name)) }
        }

    companion object {
        /** The salvage order. Parents come before children. */
        val ORDER: List<String> = listOf(
            "journal",
            "backups",
            "policy_state",
            "policy_overrides",
            "policy_triggers",
            "sims",
            "baselines",
            "incidents",
            "incident_sims",
            "incident_cells",
            "incident_gates",
            "incident_actions",
            "findings",
            "finding_evidence",
        )

        /** The rows in one write transaction. */
        const val CHUNK_ROWS: Int = 500

        /** The most rows read from one table. */
        const val MAX_ROWS_PER_TABLE: Long = 2_000_000L
    }
}
