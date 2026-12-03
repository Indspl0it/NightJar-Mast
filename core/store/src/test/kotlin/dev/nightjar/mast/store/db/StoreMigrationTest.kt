package dev.nightjar.mast.store.db

import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.SchemaMetaRow
import dev.nightjar.mast.store.crypto.StoreKeys
import dev.nightjar.mast.store.travel.RoomArrivalStore
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * A store file of schema version 1, 2, 3 or 4 opens as the current version: the new table appears, the
 * shadow-mode and paging tables, the shadow columns and the emergency column of the events go, no
 * other row changes, the version row is current, and the shape equals a new file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreMigrationTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var file: File
    private var migrated: NightJarDatabase? = null

    @Before
    fun setUp() {
        file = context.getDatabasePath(StoreKeys.DATABASE_NAME)
        file.parentFile?.mkdirs()
        file.delete()
        // A version 1 file, made as Room made it (the exported version 1 schema), with rows in two tables.
        makeOldFile(version = 1) { }
    }

    /** Writes an old store file of [version] as Room made it, with the schema-meta and gap rows, then [extra] rows. */
    private fun makeOldFile(version: Int, extra: (SQLiteDatabase) -> Unit) {
        file.delete()
        val old = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            SchemaFiles.roomStatements(version).forEach { old.execSQL(it) }
            old.execSQL("INSERT INTO schema_meta (key, value) VALUES ('${SchemaMetaRow.KEY_SCHEMA_VERSION}', '$version')")
            old.execSQL("INSERT INTO schema_meta (key, value) VALUES ('${SchemaMetaRow.KEY_CREATED_MS}', '1234')")
            old.execSQL("INSERT INTO monitoring_gaps (start_ms, end_ms, cause, sim_id) VALUES (10, 20, 'reboot', 0)")
            extra(old)
            old.version = version
        } finally {
            old.close()
        }
    }

    @After
    fun tearDown() {
        migrated?.close()
        file.delete()
    }

    private fun open(): NightJarDatabase =
        NightJarDatabase.build(context, FrameworkSQLiteOpenHelperFactory()).also { migrated = it }

    /**
     * Opens like production: the SQLCipher helper turns `foreign_keys` on for each connection before
     * Room sees it, so a migration that copied a parent table would cascade into its child rows.
     */
    private fun openWithForeignKeys(): NightJarDatabase =
        NightJarDatabase.build(context, ForeignKeysOnFactory(FrameworkSQLiteOpenHelperFactory())).also { migrated = it }

    /** True when the test engine has `ALTER TABLE ... DROP COLUMN` (SQLite 3.35 or newer). */
    private fun engineDropsColumns(): Boolean {
        val probe = SQLiteDatabase.create(null)
        val version = try {
            probe.rawQuery("SELECT sqlite_version()", null).use { if (it.moveToFirst()) it.getString(0) else "" }
        } finally {
            probe.close()
        }
        val parts = version.split('.').map { it.toIntOrNull() ?: 0 }
        val major = parts.getOrElse(0) { 0 }
        val minor = parts.getOrElse(1) { 0 }
        return major > 3 || (major == 3 && minor >= 35)
    }

    /** Wraps [delegate] so that every connection gets `foreign_keys=ON` in its configure step. */
    private class ForeignKeysOnFactory(private val delegate: SupportSQLiteOpenHelper.Factory) : SupportSQLiteOpenHelper.Factory {
        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
            val inner = configuration.callback
            val callback = object : SupportSQLiteOpenHelper.Callback(inner.version) {
                override fun onConfigure(db: SupportSQLiteDatabase) {
                    db.setForeignKeyConstraintsEnabled(true)
                    inner.onConfigure(db)
                }

                override fun onCreate(db: SupportSQLiteDatabase) = inner.onCreate(db)

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                    inner.onUpgrade(db, oldVersion, newVersion)

                override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                    inner.onDowngrade(db, oldVersion, newVersion)

                override fun onOpen(db: SupportSQLiteDatabase) = inner.onOpen(db)

                override fun onCorruption(db: SupportSQLiteDatabase) = inner.onCorruption(db)
            }
            return delegate.create(
                SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                    .name(configuration.name)
                    .callback(callback)
                    .noBackupDirectory(configuration.useNoBackupDirectory)
                    .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
                    .build(),
            )
        }
    }

    @Test
    fun versionOneMovesToTheCurrentVersionAndKeepsEveryOldRow() = runTest {
        val db = open()
        // The open runs the migration, and Room then checks the shape against the entities.
        val sqlite = db.openHelper.writableDatabase
        assertThat(sqlite.version).isEqualTo(NightJarDatabase.VERSION)

        sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_SCHEMA_VERSION}'").use {
            assertThat(it.moveToFirst()).isTrue()
            assertThat(it.getString(0)).isEqualTo(NightJarDatabase.VERSION.toString())
        }
        sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_CREATED_MS}'").use {
            assertThat(it.moveToFirst()).isTrue()
            assertThat(it.getString(0)).isEqualTo("1234")
        }
        sqlite.query("SELECT start_ms, end_ms, cause, sim_id FROM monitoring_gaps").use {
            assertThat(it.count).isEqualTo(1)
            it.moveToFirst()
            assertThat(it.getLong(0)).isEqualTo(10L)
            assertThat(it.getLong(1)).isEqualTo(20L)
            assertThat(it.getString(2)).isEqualTo("reboot")
            assertThat(it.getInt(3)).isEqualTo(0)
        }
    }

    @Test
    fun versionTwoLosesTheShadowAndPagingTablesAndColumnsAndKeepsEveryIncidentAndFinding() = runTest {
        makeOldFile(version = 2) { old ->
            old.execSQL(
                "INSERT INTO incidents (id, kind, verdict, verdict_max, verdict_pre_gate, state, signature_hash, " +
                    "opened_ms, last_ms, fold_count, rule_version, shadow) " +
                    "VALUES (7, 'forced_2g', 1, 1, 1, 'open', 'sig', 100, 200, 1, 'r1', 1)",
            )
            old.execSQL("INSERT INTO incident_cells (incident_id, cell_key, role) VALUES (7, 'c1', 'serving')")
            old.execSQL(
                "INSERT INTO incidents (id, kind, verdict, verdict_max, verdict_pre_gate, state, signature_hash, " +
                    "opened_ms, last_ms, fold_count, rule_version, shadow) " +
                    "VALUES (8, 'unusual_paging', 1, 1, 1, 'closed', 'sig2', 300, 400, 1, 'r1', 0)",
            )
            old.execSQL(
                "INSERT INTO findings (id, incident_id, analyzer_id, analyzer_version, analyzer_origin, signal_id, " +
                    "severity, strength, reason_key, ts_ms, gates_evaluated, shadow) " +
                    "VALUES (9, 7, 'a', 1, 'bundled', 's', 'low', 'weak', 'why', 150, '[]', 1)",
            )
            old.execSQL(
                "INSERT INTO shadow_verdicts (ts_ms, signal_id, incident_kind, would_be_verdict, live_verdict, " +
                    "live_incident_id, finding_id) VALUES (150, 's', 'forced_2g', 1, 0, 7, 9)",
            )
            old.execSQL(
                "INSERT INTO signal_validation (signal_id, state, parser_captures, changed_ms, changed_by) " +
                    "VALUES ('s', 'shadow', 0, 1, 'bundled')",
            )
            old.execSQL(
                "INSERT INTO paging_records (ts_ms, sim_id, identity_type, matched_to_self, followed_by) " +
                    "VALUES (150, 0, 'tmsi', 1, 'none')",
            )
            old.execSQL(
                "INSERT INTO paging_bins (sim_id, bin_start_ms, count, imsi_count, matched_count, no_followup_count) " +
                    "VALUES (0, 0, 3, 0, 3, 0)",
            )
        }
        val sqlite = open().openHelper.writableDatabase
        assertThat(sqlite.version).isEqualTo(NightJarDatabase.VERSION)
        val migratedSchema = SchemaInspector { sqlite.query(it) }
        assertThat(migratedSchema.tables())
            .containsNoneOf("shadow_verdicts", "signal_validation", "paging_records", "paging_bins")
        sqlite.query("SELECT name FROM sqlite_master WHERE name = 'idx_paging_sim_ts'").use {
            assertThat(it.count).isEqualTo(0)
        }
        assertThat(migratedSchema.columns("incidents").joinToString()).doesNotContain("shadow")
        assertThat(migratedSchema.columns("findings").joinToString()).doesNotContain("shadow")
        sqlite.query("SELECT id, kind, rule_version FROM incidents ORDER BY id").use {
            assertThat(it.count).isEqualTo(2)
            it.moveToFirst()
            assertThat(it.getLong(0)).isEqualTo(7L)
            assertThat(it.getString(1)).isEqualTo("forced_2g")
            assertThat(it.getString(2)).isEqualTo("r1")
            // The removed unusual-paging type becomes information: the row stays.
            it.moveToNext()
            assertThat(it.getLong(0)).isEqualTo(8L)
            assertThat(it.getString(1)).isEqualTo("info")
        }
        sqlite.query("SELECT id, incident_id, reason_key, replay_run_id FROM findings").use {
            assertThat(it.count).isEqualTo(1)
            it.moveToFirst()
            assertThat(it.getLong(0)).isEqualTo(9L)
            assertThat(it.getLong(1)).isEqualTo(7L)
            assertThat(it.getString(2)).isEqualTo("why")
            assertThat(it.isNull(3)).isTrue()
        }
        // The child rows of the incident stay: the migration does not cascade.
        sqlite.query("SELECT cell_key FROM incident_cells WHERE incident_id = 7").use { assertThat(it.count).isEqualTo(1) }
        // Rows of the tables that stay are untouched by the drops.
        sqlite.query("SELECT start_ms FROM monitoring_gaps").use { assertThat(it.count).isEqualTo(1) }
        sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_SCHEMA_VERSION}'").use {
            it.moveToFirst()
            assertThat(it.getString(0)).isEqualTo(NightJarDatabase.VERSION.toString())
        }
    }

    @Test
    fun versionThreeLosesTheEmergencyColumnAndKeepsEveryEventAndPin() = runTest {
        makeOldFile(version = 3) { old ->
            old.execSQL(
                "INSERT INTO incidents (id, kind, verdict, verdict_max, verdict_pre_gate, state, signature_hash, " +
                    "opened_ms, last_ms, fold_count, rule_version) " +
                    "VALUES (7, 'info', 0, 0, 0, 'open', 'sig', 100, 200, 1, 'r1')",
            )
            // One event with the old emergency tag and one without it.
            old.execSQL(
                "INSERT INTO events (id, boot_id, source, seq, ts_elapsed_ns, ts_ms, sim_id, confidence, backend, " +
                    "type, schema_version, payload, raw_refs, qdb_ref, cell_key, emergency) " +
                    "VALUES (11, 'b1', 7, 41, 5000, 150, NULL, 3, 'aosp', 10, 1, X'0A01', X'01', 'q1', 'c1', 1)",
            )
            old.execSQL(
                "INSERT INTO events (id, boot_id, source, seq, ts_elapsed_ns, ts_ms, sim_id, confidence, backend, " +
                    "type, schema_version, payload, raw_refs, qdb_ref, cell_key, emergency) " +
                    "VALUES (12, 'b1', 7, 42, 6000, 160, NULL, 2, 'aosp', 11, 1, X'0B', NULL, NULL, NULL, 0)",
            )
            old.execSQL("INSERT INTO pinned_events (incident_id, event_id) VALUES (7, 11)")
        }
        // Foreign keys on, as in production.
        val db = openWithForeignKeys()
        if (!engineDropsColumns()) {
            // An engine without DROP COLUMN would need a copy of the table, which would cascade into
            // the pins with foreign keys on: the open fails loudly and the version 3 file stays.
            assertThat(runCatching { db.openHelper.writableDatabase }.isFailure).isTrue()
            db.close()
            migrated = null
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { old ->
                assertThat(old.version).isEqualTo(3)
                old.rawQuery("SELECT COUNT(*) FROM pinned_events", null).use { it.moveToFirst(); assertThat(it.getInt(0)).isEqualTo(1) }
            }
            return@runTest
        }
        val sqlite = db.openHelper.writableDatabase
        sqlite.query("PRAGMA foreign_keys").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(1)
        }
        assertThat(sqlite.version).isEqualTo(NightJarDatabase.VERSION)
        val migratedSchema = SchemaInspector { sqlite.query(it) }
        assertThat(migratedSchema.columnTypes("events")).doesNotContainKey("emergency")
        sqlite.query(
            "SELECT id, boot_id, source, seq, ts_elapsed_ns, ts_ms, sim_id, confidence, backend, type, " +
                "schema_version, payload, raw_refs, qdb_ref, cell_key FROM events ORDER BY id",
        ).use {
            assertThat(it.count).isEqualTo(2)
            it.moveToFirst()
            assertThat(it.getLong(0)).isEqualTo(11L)
            assertThat(it.getString(1)).isEqualTo("b1")
            assertThat(it.getInt(2)).isEqualTo(7)
            assertThat(it.getLong(3)).isEqualTo(41L)
            assertThat(it.getLong(4)).isEqualTo(5000L)
            assertThat(it.getLong(5)).isEqualTo(150L)
            assertThat(it.isNull(6)).isTrue()
            assertThat(it.getInt(7)).isEqualTo(3)
            assertThat(it.getString(8)).isEqualTo("aosp")
            assertThat(it.getInt(9)).isEqualTo(10)
            assertThat(it.getInt(10)).isEqualTo(1)
            assertThat(it.getBlob(11)).isEqualTo(byteArrayOf(0x0A, 0x01))
            assertThat(it.getBlob(12)).isEqualTo(byteArrayOf(0x01))
            assertThat(it.getString(13)).isEqualTo("q1")
            assertThat(it.getString(14)).isEqualTo("c1")
            it.moveToNext()
            assertThat(it.getLong(0)).isEqualTo(12L)
            assertThat(it.getLong(3)).isEqualTo(42L)
            assertThat(it.isNull(12)).isTrue()
            assertThat(it.isNull(14)).isTrue()
        }
        // The pin of the event stays: the migration does not cascade.
        sqlite.query("SELECT event_id FROM pinned_events WHERE incident_id = 7").use {
            assertThat(it.count).isEqualTo(1)
            it.moveToFirst()
            assertThat(it.getLong(0)).isEqualTo(11L)
        }
        // The unique rule of the events stays: a second row with the same boot, source and sequence fails.
        val duplicate = runCatching {
            sqlite.execSQL(
                "INSERT INTO events (boot_id, source, seq, ts_elapsed_ns, ts_ms, confidence, backend, type, " +
                    "schema_version, payload) VALUES ('b1', 7, 41, 1, 1, 1, 'aosp', 10, 1, X'00')",
            )
        }
        assertThat(duplicate.isFailure).isTrue()
        sqlite.query("SELECT start_ms FROM monitoring_gaps").use { assertThat(it.count).isEqualTo(1) }
        sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_SCHEMA_VERSION}'").use {
            it.moveToFirst()
            assertThat(it.getString(0)).isEqualTo(NightJarDatabase.VERSION.toString())
        }
    }

    @Test
    fun versionFourMovesToFiveWithOnlyTheNewTableAndKeepsEveryRow() = runTest {
        makeOldFile(version = 4) { old ->
            old.execSQL(
                "INSERT INTO sims (id, iccid_hash, chip_color, first_seen_ms, last_seen_ms, active) " +
                    "VALUES (3, 'hash-3', 'sim_a', 1, 2, 1)",
            )
            old.execSQL(
                "INSERT INTO analyzer_state (analyzer_id, sim_id, analyzer_version, state, last_seq, checkpoint_ms) " +
                    "VALUES ('sim_swap', 0, 3, X'0102', 9, 55)",
            )
            old.execSQL(
                "INSERT INTO events (id, boot_id, source, seq, ts_elapsed_ns, ts_ms, sim_id, confidence, backend, " +
                    "type, schema_version, payload) VALUES (11, 'b1', 7, 41, 5000, 150, 3, 3, 'aosp', 10, 1, X'0A01')",
            )
            old.execSQL("INSERT INTO pins (from_ms, to_ms, sim_id, reason, created_ms) VALUES (1, 2, 3, 'user', 4)")
        }
        // Foreign keys on, as in production: a migration that copied a parent table would cascade.
        val db = openWithForeignKeys()
        val sqlite = db.openHelper.writableDatabase
        sqlite.query("PRAGMA foreign_keys").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(1)
        }
        assertThat(sqlite.version).isEqualTo(NightJarDatabase.VERSION)
        // The new table is there with the right columns and key, and it starts empty.
        val schema = SchemaInspector { sqlite.query(it) }
        assertThat(schema.tables()).contains("analyzer_history")
        assertThat(schema.primaryKey("analyzer_history")).containsExactly("sim_slot", "analyzer_id").inOrder()
        assertThat(schema.columnTypes("analyzer_history").keys)
            .containsExactly("sim_slot", "analyzer_id", "codec_version", "payload", "updated_at_ms")
        sqlite.query("SELECT COUNT(*) FROM analyzer_history").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(0)
        }
        // No other row changed.
        sqlite.query("SELECT sim_id, analyzer_version, state, last_seq, checkpoint_ms FROM analyzer_state").use {
            assertThat(it.count).isEqualTo(1)
            it.moveToFirst()
            assertThat(it.getLong(0)).isEqualTo(0L)
            assertThat(it.getInt(1)).isEqualTo(3)
            assertThat(it.getBlob(2)).isEqualTo(byteArrayOf(1, 2))
            assertThat(it.getLong(3)).isEqualTo(9L)
            assertThat(it.getLong(4)).isEqualTo(55L)
        }
        sqlite.query("SELECT id, sim_id, seq FROM events").use {
            assertThat(it.count).isEqualTo(1)
            it.moveToFirst()
            assertThat(it.getLong(0)).isEqualTo(11L)
            assertThat(it.getLong(1)).isEqualTo(3L)
            assertThat(it.getLong(2)).isEqualTo(41L)
        }
        sqlite.query("SELECT COUNT(*) FROM sims").use { it.moveToFirst(); assertThat(it.getInt(0)).isEqualTo(1) }
        sqlite.query("SELECT COUNT(*) FROM pins").use { it.moveToFirst(); assertThat(it.getInt(0)).isEqualTo(1) }
        sqlite.query("SELECT start_ms FROM monitoring_gaps").use { assertThat(it.count).isEqualTo(1) }
        // The open runs every migration up to the current version, so the version row is the current one.
        sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_SCHEMA_VERSION}'").use {
            it.moveToFirst()
            assertThat(it.getString(0)).isEqualTo(NightJarDatabase.VERSION.toString())
        }
        sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_CREATED_MS}'").use {
            it.moveToFirst()
            assertThat(it.getString(0)).isEqualTo("1234")
        }
        // The new table works and its key is unique per slot and analyzer.
        sqlite.execSQL(
            "INSERT INTO analyzer_history (sim_slot, analyzer_id, codec_version, payload, updated_at_ms) " +
                "VALUES (0, 'sim_swap', 1, X'01', 5)",
        )
        val duplicate = runCatching {
            sqlite.execSQL(
                "INSERT INTO analyzer_history (sim_slot, analyzer_id, codec_version, payload, updated_at_ms) " +
                    "VALUES (0, 'sim_swap', 1, X'02', 6)",
            )
        }
        assertThat(duplicate.isFailure).isTrue()
    }

    @Test
    fun versionFiveMovesToSixWithOnlyTheMapRegionTableAndKeepsEveryRow() = runTest {
        makeOldFile(version = 5) { old ->
            old.execSQL(
                "INSERT INTO analyzer_history (sim_slot, analyzer_id, codec_version, payload, updated_at_ms) " +
                    "VALUES (0, 'sim_swap', 1, X'01', 5)",
            )
            old.execSQL(
                "INSERT INTO tile_boxes (west, south, east, north, zmin, zmax, kind, city_key, tile_count, " +
                    "done_count, bytes, state, created_ms, last_used_ms) " +
                    "VALUES (1.0, 2.0, 3.0, 4.0, 0, 14, 'wide', NULL, 10, 10, 2048, 'complete', 7, NULL)",
            )
        }
        val db = openWithForeignKeys()
        val sqlite = db.openHelper.writableDatabase
        assertThat(sqlite.version).isEqualTo(NightJarDatabase.VERSION)
        val schema = SchemaInspector { sqlite.query(it) }
        assertThat(schema.tables()).contains("map_regions")
        assertThat(schema.primaryKey("map_regions")).containsExactly("id", "build").inOrder()
        assertThat(schema.columnTypes("map_regions").keys).containsExactly(
            "id", "build", "name", "country", "west", "south", "east", "north", "bytes", "done_bytes", "sha256",
            "etag", "state", "pinned", "created_ms", "last_used_ms", "file_name",
        )
        sqlite.query("SELECT COUNT(*) FROM map_regions").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(0)
        }
        // No other row changed: the old map boxes stay until a region file covers them.
        sqlite.query("SELECT bytes, state FROM tile_boxes").use {
            assertThat(it.count).isEqualTo(1)
            it.moveToFirst()
            assertThat(it.getLong(0)).isEqualTo(2048L)
            assertThat(it.getString(1)).isEqualTo("complete")
        }
        sqlite.query("SELECT COUNT(*) FROM analyzer_history").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(1)
        }
        sqlite.query("SELECT start_ms FROM monitoring_gaps").use { assertThat(it.count).isEqualTo(1) }
        sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_SCHEMA_VERSION}'").use {
            it.moveToFirst()
            assertThat(it.getString(0)).isEqualTo("6")
        }
        sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_CREATED_MS}'").use {
            it.moveToFirst()
            assertThat(it.getString(0)).isEqualTo("1234")
        }
        // The new table works: a second build of a region is its own row, the same build is a conflict.
        val insert = "INSERT INTO map_regions (id, build, name, country, west, south, east, north, bytes, " +
            "done_bytes, sha256, etag, state, pinned, created_ms, last_used_ms, file_name) " +
            "VALUES ('in-karnataka', '%s', 'Karnataka', 'IN', 74.0, 11.0, 79.0, 19.0, 100, 0, 'ab', NULL, " +
            "'pending', 0, 1, NULL, '%s.pmtiles')"
        sqlite.execSQL(String.format(insert, "20261201", "20261201"))
        sqlite.execSQL(String.format(insert, "20270101", "20270101"))
        val duplicate = runCatching { sqlite.execSQL(String.format(insert, "20261201", "20261201")) }
        assertThat(duplicate.isFailure).isTrue()
    }

    @Test
    fun theMigratedFileHasTheShapeOfTheCurrentSchemaText() {
        val db = open()
        val migratedSchema = SchemaInspector { db.openHelper.writableDatabase.query(it) }
        val ddl = SchemaInspector.platformDatabase(SchemaFiles.ddl)
        try {
            val ddlSchema = SchemaInspector { ddl.rawQuery(it, null) }
            assertThat(migratedSchema.tables()).containsExactlyElementsIn(ddlSchema.tables())
            val names = ddlSchema.namedIndexes()
            ddlSchema.tables().forEach { table ->
                assertWithMessage("columns of $table")
                    .that(migratedSchema.columns(table)).isEqualTo(ddlSchema.columns(table))
                assertWithMessage("indexes of $table")
                    .that(migratedSchema.indexes(table, names)).isEqualTo(ddlSchema.indexes(table, names))
            }
        } finally {
            ddl.close()
        }
    }

    @Test
    fun theNewTableWorksAfterTheMigration() = runTest {
        val store = RoomArrivalStore(open())
        store.add(ArrivalRecord(atMs = 5_000, sim = SimSlot(1), mcc = "424", placeName = "United Arab Emirates", reason = "new_country", offMinutes = 190))
        val back = store.between(0, 10_000).single()
        assertThat(back.sim).isEqualTo(SimSlot(1))
        assertThat(back.mcc).isEqualTo("424")
        assertThat(back.placeName).isEqualTo("United Arab Emirates")
        assertThat(back.offMinutes).isEqualTo(190L)
    }
}
