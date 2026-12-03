package dev.nightjar.mast.store.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.store.api.SchemaMetaRow

/**
 * The schema migrations of the store. Version 2 only adds. Version 3 removes the shadow-mode tables
 * and columns and the paging tables, and keeps every other row. Version 4 removes the emergency
 * column of the events and keeps every row. Version 5 only adds the analyzer history table. Version 6
 * only adds the map region table. The migrated file and a new file have the same shape (the
 * migration test compares them with the schema text: `schema-v1.sql`, then `schema-v2.sql`,
 * `schema-v3.sql`, `schema-v4.sql`, `schema-v5.sql` and `schema-v6.sql`).
 */
internal object StoreMigrations {

    /** Version 2 adds the `arrival_entries` table for the "Arrived" rows of the timeline. */
    val MIGRATION_1_2: Migration = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `arrival_entries` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`ts_ms` INTEGER NOT NULL, " +
                    "`sim_id` INTEGER NOT NULL, " +
                    "`mcc` TEXT NOT NULL, " +
                    "`place_name` TEXT, " +
                    "`reason` TEXT NOT NULL, " +
                    "`off_minutes` INTEGER NOT NULL)",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `idx_arrival_ts` ON `arrival_entries` (`ts_ms`)")
            db.execSQL(
                "UPDATE schema_meta SET value = ? WHERE `key` = ?",
                arrayOf<Any?>("2", SchemaMetaRow.KEY_SCHEMA_VERSION),
            )
        }
    }

    /**
     * Version 3 removes trial (shadow) mode: the `shadow_verdicts` and `signal_validation` tables and
     * the `shadow` column of `incidents` and `findings`. It also removes the `paging_records` and
     * `paging_bins` tables of the removed unusual-paging detector. Every other row stays. An incident
     * of the removed type `unusual_paging` becomes an `info` incident, so it does not vanish from the
     * lists.
     *
     * The column is dropped in place (`ALTER TABLE ... DROP COLUMN`) and not by copying the table: the
     * store runs with foreign keys on, and dropping `incidents` or `findings` would cascade and delete
     * their child rows. The shadow columns are in no index, key or constraint, so the drop is allowed,
     * and the remaining columns and indexes keep their order and shape. An SQLite engine older than
     * 3.35 has no `DROP COLUMN`: only the platform engine of a unit test runs here, with foreign keys
     * off, and [rebuildWithoutColumn] copies the table instead.
     */
    val MIGRATION_2_3: Migration = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP INDEX IF EXISTS `idx_shadow_signal_ts`")
            db.execSQL("DROP TABLE IF EXISTS `shadow_verdicts`")
            db.execSQL("DROP TABLE IF EXISTS `signal_validation`")
            db.execSQL("DROP INDEX IF EXISTS `idx_paging_sim_ts`")
            db.execSQL("DROP TABLE IF EXISTS `paging_records`")
            db.execSQL("DROP TABLE IF EXISTS `paging_bins`")
            dropColumn(db, "incidents", "shadow")
            dropColumn(db, "findings", "shadow")
            // The unusual-paging incident type is removed. Its old rows stay and show as information.
            db.execSQL("UPDATE `incidents` SET `kind` = 'info' WHERE `kind` = 'unusual_paging'")
            db.execSQL(
                "UPDATE schema_meta SET value = ? WHERE `key` = ?",
                arrayOf<Any?>("3", SchemaMetaRow.KEY_SCHEMA_VERSION),
            )
        }
    }

    /**
     * Version 4 removes the `emergency` column of `events`. It held an emergency tag of each event,
     * which no producer sets any more: the call context, not the event, says whether an emergency
     * call is active. Every event row and every row that points to one stays.
     *
     * The column is in no index, key or constraint, so it is dropped in place, as in [MIGRATION_2_3]:
     * `pinned_events` points to `events` with `ON DELETE CASCADE`, so a copy of the table with
     * foreign keys on would delete the pins.
     */
    val MIGRATION_3_4: Migration = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            dropColumn(db, "events", "emergency")
            db.execSQL(
                "UPDATE schema_meta SET value = ? WHERE `key` = ?",
                arrayOf<Any?>("4", SchemaMetaRow.KEY_SCHEMA_VERSION),
            )
        }
    }

    /**
     * Version 5 adds the `analyzer_history` table: the long-lived memory of the analyzers (places,
     * hashes, a modem build) that must outlive a restart of the phone. It only creates the table.
     * No row of any other table changes, no table is copied, and no data is dropped.
     */
    val MIGRATION_4_5: Migration = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `analyzer_history` (" +
                    "`sim_slot` INTEGER NOT NULL, " +
                    "`analyzer_id` TEXT NOT NULL, " +
                    "`codec_version` INTEGER NOT NULL, " +
                    "`payload` BLOB NOT NULL, " +
                    "`updated_at_ms` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`sim_slot`, `analyzer_id`))",
            )
            db.execSQL(
                "UPDATE schema_meta SET value = ? WHERE `key` = ?",
                arrayOf<Any?>("5", SchemaMetaRow.KEY_SCHEMA_VERSION),
            )
        }
    }

    /**
     * Version 6 adds the `map_regions` table: one row for each build of a downloaded map region file.
     * It only creates the table. No row of any other table changes, no table is copied, and no data
     * is dropped. The old `tile_boxes` rows stay: the app removes a box only when a region file
     * covers it.
     */
    val MIGRATION_5_6: Migration = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `map_regions` (" +
                    "`id` TEXT NOT NULL, " +
                    "`build` TEXT NOT NULL, " +
                    "`name` TEXT NOT NULL, " +
                    "`country` TEXT NOT NULL, " +
                    "`west` REAL NOT NULL, " +
                    "`south` REAL NOT NULL, " +
                    "`east` REAL NOT NULL, " +
                    "`north` REAL NOT NULL, " +
                    "`bytes` INTEGER NOT NULL, " +
                    "`done_bytes` INTEGER NOT NULL, " +
                    "`sha256` TEXT NOT NULL, " +
                    "`etag` TEXT, " +
                    "`state` TEXT NOT NULL, " +
                    "`pinned` INTEGER NOT NULL, " +
                    "`created_ms` INTEGER NOT NULL, " +
                    "`last_used_ms` INTEGER, " +
                    "`file_name` TEXT NOT NULL, " +
                    "PRIMARY KEY(`id`, `build`))",
            )
            db.execSQL(
                "UPDATE schema_meta SET value = ? WHERE `key` = ?",
                arrayOf<Any?>("6", SchemaMetaRow.KEY_SCHEMA_VERSION),
            )
        }
    }

    private fun dropColumn(db: SupportSQLiteDatabase, table: String, column: String) {
        if (supportsDropColumn(db)) {
            db.execSQL("ALTER TABLE `$table` DROP COLUMN `$column`")
        } else {
            rebuildWithoutColumn(db, table, column)
        }
    }

    /** True when the engine is SQLite 3.35 or newer, the first version with `DROP COLUMN`. */
    private fun supportsDropColumn(db: SupportSQLiteDatabase): Boolean {
        val version = db.query("SELECT sqlite_version()").use { if (it.moveToFirst()) it.getString(0) else "" }
        val parts = version.split('.').map { it.toIntOrNull() ?: 0 }
        val major = parts.getOrElse(0) { 0 }
        val minor = parts.getOrElse(1) { 0 }
        return major > 3 || (major == 3 && minor >= 35)
    }

    /**
     * Copies [table] without [column]: new table, copy of the rows, drop, rename, indexes again.
     * Only for an engine without `DROP COLUMN`. With foreign keys on, the drop of the parent table
     * would cascade into the child rows, so this refuses to run then and the open fails loudly.
     */
    private fun rebuildWithoutColumn(db: SupportSQLiteDatabase, table: String, column: String) {
        val foreignKeysOn = db.query("PRAGMA foreign_keys").use { it.moveToFirst() && it.getInt(0) != 0 }
        check(!foreignKeysOn) { "The engine cannot drop a column and foreign keys are on" }
        val createSql = db.query("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf(table))
            .use { if (it.moveToFirst()) it.getString(0) else null }
        checkNotNull(createSql) { "Table $table is missing" }
        val indexSql = buildList {
            db.query(
                "SELECT sql FROM sqlite_master WHERE type = 'index' AND tbl_name = ? AND sql IS NOT NULL",
                arrayOf(table),
            ).use { while (it.moveToNext()) add(it.getString(0)) }
        }
        val kept = buildList {
            db.query("PRAGMA table_info(`$table`)").use {
                val name = it.getColumnIndexOrThrow("name")
                while (it.moveToNext()) if (it.getString(name) != column) add(it.getString(name))
            }
        }
        val columnDefinition = Regex(",\\s*`?" + Regex.escape(column) + "`?\\s[^,)]*")
        val rebuilt = createSql.replaceFirst(columnDefinition, "")
        check(rebuilt != createSql) { "Column $column is not in the definition of $table" }
        val temp = "${table}__rebuild"
        val columns = kept.joinToString(", ") { "`$it`" }
        db.execSQL(rebuilt.replaceFirst(Regex("^CREATE TABLE\\s+`?" + Regex.escape(table) + "`?"), "CREATE TABLE `$temp`"))
        db.execSQL("INSERT INTO `$temp` ($columns) SELECT $columns FROM `$table`")
        db.execSQL("DROP TABLE `$table`")
        db.execSQL("ALTER TABLE `$temp` RENAME TO `$table`")
        indexSql.forEach { db.execSQL(it) }
    }

    /** Every migration, in order. */
    val ALL: Array<Migration> = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
}
