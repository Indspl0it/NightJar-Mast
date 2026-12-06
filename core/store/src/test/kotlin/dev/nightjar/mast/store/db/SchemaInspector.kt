package dev.nightjar.mast.store.db

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * Reads the shape of a SQLite database through PRAGMA queries, so two databases made in different
 * ways (the schema text, Room, the exported Room SQL) can be compared.
 *
 * Allowed differences, and no others:
 * - Room makes every primary-key column NOT NULL. The null rule of a primary-key column is not compared.
 * - Room gives row-id keys AUTOINCREMENT. PRAGMA output does not show it.
 * - Room writes a UNIQUE constraint of the schema text as a unique index on the same columns. A
 *   unique index whose name is not in the schema text is compared by its columns only.
 */
internal class SchemaInspector(private val query: (String) -> Cursor) {

    /** User tables in creation order, without SQLite, Room and Android bookkeeping tables. */
    fun tables(): List<String> =
        query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY rowid").rows { getString(0) }
            .filterNot { it in BOOKKEEPING_TABLES || it.startsWith("sqlite_") }

    /** Names of the indexes made by CREATE INDEX (not by a constraint). */
    fun namedIndexes(): Set<String> =
        query("SELECT name FROM sqlite_master WHERE type = 'index' AND sql IS NOT NULL").rows { getString(0) }.toSet()

    /** One line per column: name, type, null rule, default and primary-key position. */
    fun columns(table: String): List<String> = query("PRAGMA table_info(`$table`)").rows {
        val name = getString(getColumnIndexOrThrow("name"))
        val type = getString(getColumnIndexOrThrow("type")).uppercase()
        val pk = getInt(getColumnIndexOrThrow("pk"))
        val notNull = if (pk > 0) 0 else getInt(getColumnIndexOrThrow("notnull"))
        val default = getString(getColumnIndexOrThrow("dflt_value"))
        "$name $type notnull=$notNull default=$default pk=$pk"
    }

    /** Column names and types of [table]. */
    fun columnTypes(table: String): Map<String, String> = query("PRAGMA table_info(`$table`)").rows {
        getString(getColumnIndexOrThrow("name")) to getString(getColumnIndexOrThrow("type")).uppercase()
    }.toMap()

    /**
     * Indexes of [table] except primary-key indexes. An index named in [schemaIndexNames] is described
     * by name, uniqueness and columns. Any other unique index is a UNIQUE constraint, described by
     * its columns. Any other index is marked "extra" and never matches the schema text.
     */
    fun indexes(table: String, schemaIndexNames: Set<String>): List<String> =
        query("PRAGMA index_list(`$table`)").rows {
            Triple(
                getString(getColumnIndexOrThrow("name")),
                getInt(getColumnIndexOrThrow("unique")),
                getString(getColumnIndexOrThrow("origin")),
            )
        }.filter { (_, _, origin) -> origin != "pk" }
            .map { (name, unique, _) ->
                val cols = query("PRAGMA index_info(`$name`)").rows { getString(getColumnIndexOrThrow("name")) }
                when {
                    name in schemaIndexNames -> "index $name unique=$unique (${cols.joinToString()})"
                    unique == 1 -> "unique (${cols.joinToString()})"
                    else -> "extra index $name (${cols.joinToString()})"
                }
            }.sorted()

    /** One line per foreign key: child columns, parent table and columns, delete and update actions. */
    fun foreignKeys(table: String): List<String> = query("PRAGMA foreign_key_list(`$table`)").rows {
        ForeignKeyPart(
            id = getInt(getColumnIndexOrThrow("id")),
            seq = getInt(getColumnIndexOrThrow("seq")),
            parent = getString(getColumnIndexOrThrow("table")),
            from = getString(getColumnIndexOrThrow("from")),
            to = getString(getColumnIndexOrThrow("to")),
            onUpdate = getString(getColumnIndexOrThrow("on_update")),
            onDelete = getString(getColumnIndexOrThrow("on_delete")),
        )
    }.groupBy { it.id }.values.map { parts ->
        val ordered = parts.sortedBy { it.seq }
        val first = ordered.first()
        "(${ordered.joinToString { it.from }}) -> ${first.parent}(${ordered.joinToString { it.to }}) " +
            "delete=${first.onDelete} update=${first.onUpdate}"
    }.sorted()

    /** Primary-key columns of [table] in key order. */
    fun primaryKey(table: String): List<String> = query("PRAGMA table_info(`$table`)").rows {
        getInt(getColumnIndexOrThrow("pk")) to getString(getColumnIndexOrThrow("name"))
    }.filter { it.first > 0 }.sortedBy { it.first }.map { it.second }

    private data class ForeignKeyPart(
        val id: Int,
        val seq: Int,
        val parent: String,
        val from: String,
        val to: String,
        val onUpdate: String,
        val onDelete: String,
    )

    companion object {
        private val BOOKKEEPING_TABLES = setOf("room_master_table", "android_metadata", "sqlite_sequence")

        /** Runs every statement of [ddl] in a new in-memory platform SQLite database. */
        fun platformDatabase(ddl: String): SQLiteDatabase {
            val db = SQLiteDatabase.create(null)
            statements(ddl).forEach { db.execSQL(it) }
            return db
        }

        /**
         * The statements of a schema text. Comments run from `--` to the end of the line; the schema
         * has no `--` inside a string literal. Statements end with `;`.
         */
        fun statements(ddl: String): List<String> =
            ddl.lineSequence().joinToString("\n") { it.substringBefore("--") }
                .split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
    }
}

/** Reads every row of a cursor and closes it. */
internal fun <T> Cursor.rows(read: Cursor.() -> T): List<T> = use {
    val out = ArrayList<T>()
    while (moveToNext()) out += read()
    out
}

/** Files of the store schema folder (`core/store/schemas`), found from the test working directory. */
internal object SchemaFiles {
    private const val DDL_FILE = "schema-v1.sql"
    private const val DDL_FILE_V2 = "schema-v2.sql"
    private const val DDL_FILE_V3 = "schema-v3.sql"
    private const val DDL_FILE_V4 = "schema-v4.sql"
    private const val DDL_FILE_V5 = "schema-v5.sql"
    private const val DDL_FILE_V6 = "schema-v6.sql"
    private const val DDL_FILE_V7 = "schema-v7.sql"
    private const val DDL_FILE_V8 = "schema-v8.sql"
    private const val DDL_FILE_V9 = "schema-v9.sql"
    private const val JSON_FILE = "dev.nightjar.mast.store.db.NightJarDatabase/9.json"

    val dir: File by lazy {
        val candidates = listOf(File("schemas"), File("core/store/schemas"))
        candidates.firstOrNull { File(it, DDL_FILE).isFile }
            ?: error("Schema folder not found from ${File(".").absolutePath}")
    }

    /** The schema text of version 1 alone. */
    val ddlV1: String get() = File(dir, DDL_FILE).readText()

    /** The full schema text of version 4: version 1, then the changes of version 2, 3 and 4. */
    val ddlV4: String get() = ddlV1 + "\n" + File(dir, DDL_FILE_V2).readText() + "\n" +
        File(dir, DDL_FILE_V3).readText() + "\n" + File(dir, DDL_FILE_V4).readText()

    /** The full schema text of version 5: version 4, then the changes of version 5. */
    val ddlV5: String get() = ddlV4 + "\n" + File(dir, DDL_FILE_V5).readText()

    /** The full schema text of version 6: version 5, then the changes of version 6. */
    val ddlV6: String get() = ddlV5 + "\n" + File(dir, DDL_FILE_V6).readText()

    /** The full schema text of version 7: version 6, then the changes of version 7. */
    val ddlV7: String get() = ddlV6 + "\n" + File(dir, DDL_FILE_V7).readText()

    /** The full schema text of version 8: version 7, then the changes of version 8. */
    val ddlV8: String get() = ddlV7 + "\n" + File(dir, DDL_FILE_V8).readText()

    /** The full schema text of the current version: version 8, then the changes of version 9. */
    val ddl: String get() = ddlV8 + "\n" + File(dir, DDL_FILE_V9).readText()
    val exportedJson: String get() = File(dir, JSON_FILE).readText()

    /**
     * The statements that Room made for a new file of [version]: the exported Room schema of that
     * version, tables first, then the indexes. A real install of that version holds exactly this shape
     * (Room makes every primary key column NOT NULL), so it is the faithful start of a migration test.
     */
    fun roomStatements(version: Int): List<String> {
        val entities = org.json.JSONObject(File(dir, "dev.nightjar.mast.store.db.NightJarDatabase/$version.json").readText())
            .getJSONObject("database").getJSONArray("entities")
        val tables = ArrayList<String>()
        val indexes = ArrayList<String>()
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            val name = entity.getString("tableName")
            tables += entity.getString("createSql").replace("\${TABLE_NAME}", name)
            val list = entity.optJSONArray("indices") ?: continue
            for (k in 0 until list.length()) {
                indexes += list.getJSONObject(k).getString("createSql").replace("\${TABLE_NAME}", name)
            }
        }
        return tables + indexes
    }
}
