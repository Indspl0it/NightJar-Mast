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
            // The removed unusual-paging type becomes information at step 6, and the removed information
            // type becomes the device integrity type at step 7: the row stays.
            it.moveToNext()
            assertThat(it.getLong(0)).isEqualTo(8L)
            assertThat(it.getString(1)).isEqualTo("device_integrity")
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
            assertThat(it.getString(0)).isEqualTo(NightJarDatabase.VERSION.toString())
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

    private fun insertIncident(old: SQLiteDatabase, id: Long, kind: String, verdict: Int = 0) {
        old.execSQL(
            "INSERT INTO incidents (id, kind, verdict, verdict_max, verdict_pre_gate, state, signature_hash, " +
                "opened_ms, last_ms, closed_ms, fold_count, rule_version) VALUES (?, ?, ?, ?, ?, 'closed', 'sig', 100, 200, 200, 3, '1')",
            arrayOf<Any?>(id, kind, verdict, verdict, verdict),
        )
    }

    private fun insertFinding(old: SQLiteDatabase, incidentId: Long, analyzer: String, strength: String, tsMs: Long) {
        old.execSQL(
            "INSERT INTO findings (incident_id, analyzer_id, analyzer_version, analyzer_origin, signal_id, severity, " +
                "strength, reason_key, ts_ms, gates_evaluated) VALUES (?, ?, 1, 'bundled', 's', 'low', ?, 'r', ?, '[]')",
            arrayOf<Any?>(incidentId, analyzer, strength, tsMs),
        )
    }

    private fun kindOf(sqlite: SupportSQLiteDatabase, id: Long): String =
        sqlite.query("SELECT kind FROM incidents WHERE id = $id").use {
            assertThat(it.moveToFirst()).isTrue()
            it.getString(0)
        }

    @Test
    fun versionSixMovesToSevenWithTheDailyCountTableAndGivesEveryInfoIncidentARealType() = runTest {
        makeOldFile(version = 6) { old ->
            // One info incident for each analyzer that wrote info findings.
            val byAnalyzer = listOf(
                "call_forwarding_watchdog" to 1L,
                "carrier_remote_mgmt_log" to 2L,
                "sim_swap" to 3L,
                "crash_correlator" to 4L,
                "network_downgrade" to 5L,
                "identity_request" to 6L,
                "auth_failure_burst" to 7L,
                "suci_weakness" to 8L,
                "imsi_forcing_reject" to 9L,
                "sim_invalid_lockout" to 10L,
                "session_cipher_log" to 11L,
                "modem_client_audit" to 12L,
                "pipeline_health" to 13L,
                "vowifi_untrusted_wifi" to 14L,
                "unknown_future_analyzer" to 15L,
            )
            for ((analyzer, id) in byAnalyzer) {
                insertIncident(old, id, "info")
                insertFinding(old, id, analyzer, "weak", tsMs = 150)
            }
            // The strongest finding names the type, the newest wins a tie.
            insertIncident(old, 20L, "info")
            insertFinding(old, 20L, "pipeline_health", "weak", tsMs = 300)
            insertFinding(old, 20L, "call_forwarding_watchdog", "strong", tsMs = 100)
            insertFinding(old, 20L, "sim_swap", "corroboration", tsMs = 400)
            insertIncident(old, 21L, "info")
            insertFinding(old, 21L, "sim_swap", "medium", tsMs = 100)
            insertFinding(old, 21L, "crash_correlator", "medium", tsMs = 200)
            // An info incident with no finding.
            insertIncident(old, 22L, "info")
            // Other incidents keep their type and their verdict.
            insertIncident(old, 30L, "forced_2g", verdict = 2)
            insertFinding(old, 30L, "network_downgrade", "strong", tsMs = 150)
            insertIncident(old, 31L, "untrusted_tower", verdict = 1)
        }
        val db = openWithForeignKeys()
        val sqlite = db.openHelper.writableDatabase
        assertThat(sqlite.version).isEqualTo(NightJarDatabase.VERSION)
        val schema = SchemaInspector { sqlite.query(it) }
        assertThat(schema.tables()).containsAtLeast("info_daily_counts", "area_learning", "baseline_held")
        assertThat(schema.primaryKey("info_daily_counts")).containsExactly("day", "kind", "sims").inOrder()
        assertThat(schema.columnTypes("info_daily_counts").keys).containsExactly(
            "day", "kind", "sims", "finding_count", "start_ms", "end_ms",
        )
        sqlite.query("SELECT COUNT(*) FROM info_daily_counts").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(0)
        }

        val expected = mapOf(
            1L to "forwarding_changed",
            2L to "sim_command",
            3L to "sim_command",
            4L to "modem_crashed",
            5L to "network_downgraded",
            6L to "sim_id_asked",
            7L to "sim_id_asked",
            8L to "sim_id_asked",
            9L to "locked_out",
            10L to "locked_out",
            11L to "encryption_off",
            12L to "device_integrity",
            13L to "device_integrity",
            14L to "device_integrity",
            15L to "device_integrity",
            20L to "forwarding_changed",
            21L to "modem_crashed",
            22L to "device_integrity",
            30L to "forced_2g",
            31L to "untrusted_tower",
        )
        for ((id, kind) in expected) assertWithMessage("kind of incident $id").that(kindOf(sqlite, id)).isEqualTo(kind)
        sqlite.query("SELECT COUNT(*) FROM incidents WHERE kind = 'info'").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(0)
        }
        // No incident, finding, verdict, count or time changed.
        sqlite.query("SELECT COUNT(*) FROM incidents").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(expected.size)
        }
        sqlite.query("SELECT COUNT(*) FROM findings").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(15 + 3 + 2 + 1)
        }
        sqlite.query("SELECT verdict, verdict_max, fold_count, opened_ms, last_ms FROM incidents WHERE id = 30").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(2)
            assertThat(it.getInt(1)).isEqualTo(2)
            assertThat(it.getInt(2)).isEqualTo(3)
            assertThat(it.getLong(3)).isEqualTo(100L)
            assertThat(it.getLong(4)).isEqualTo(200L)
        }
        sqlite.query("SELECT verdict FROM incidents WHERE id = 1").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(0)
        }
        sqlite.query("SELECT start_ms FROM monitoring_gaps").use { assertThat(it.count).isEqualTo(1) }
        sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_SCHEMA_VERSION}'").use {
            it.moveToFirst()
            // The file moves on through version 8 in the same open.
            assertThat(it.getString(0)).isEqualTo(NightJarDatabase.VERSION.toString())
        }
        sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_CREATED_MS}'").use {
            it.moveToFirst()
            assertThat(it.getString(0)).isEqualTo("1234")
        }
        // The new table works: the same day, type and SIM set is one row.
        val insert = "INSERT INTO info_daily_counts (day, kind, sims, finding_count, start_ms, end_ms) " +
            "VALUES ('2026-12-01', 'sim_command', '0', 4, 1, 2)"
        sqlite.execSQL(insert)
        assertThat(runCatching { sqlite.execSQL(insert) }.isFailure).isTrue()
    }

    @Test
    fun versionSixWithMoreInfoIncidentsThanOneStatementHoldsKeepsEveryRow() = runTest {
        val count = 1_200L
        makeOldFile(version = 6) { old ->
            old.beginTransaction()
            try {
                for (id in 1..count) {
                    insertIncident(old, id, "info")
                    insertFinding(old, id, "identity_request", "weak", tsMs = 150)
                }
                old.setTransactionSuccessful()
            } finally {
                old.endTransaction()
            }
        }
        val sqlite = open().openHelper.writableDatabase
        sqlite.query("SELECT COUNT(*) FROM incidents WHERE kind = 'sim_id_asked'").use {
            it.moveToFirst()
            assertThat(it.getLong(0)).isEqualTo(count)
        }
        sqlite.query("SELECT COUNT(*) FROM incidents WHERE kind = 'info'").use {
            it.moveToFirst()
            assertThat(it.getLong(0)).isEqualTo(0L)
        }
    }

    @Test
    fun versionSevenMovesToEightWithOnlyTheAreaLearningAndHeldSampleTablesAndKeepsEveryRow() = runTest {
        makeOldFile(version = 7) { old ->
            old.execSQL(
                "INSERT INTO analyzer_history (sim_slot, analyzer_id, codec_version, payload, updated_at_ms) " +
                    "VALUES (0, 'sim_swap', 1, X'01', 5)",
            )
        }
        val db = openWithForeignKeys()
        val sqlite = db.openHelper.writableDatabase
        assertThat(sqlite.version).isEqualTo(NightJarDatabase.VERSION)
        val schema = SchemaInspector { sqlite.query(it) }
        assertThat(schema.tables()).containsAtLeast("area_learning", "baseline_held")
        assertThat(schema.primaryKey("area_learning")).containsExactly("iccid_hash", "area_key", "day").inOrder()
        assertThat(schema.columnTypes("area_learning").keys).containsExactly("iccid_hash", "area_key", "day")
        assertThat(schema.primaryKey("baseline_held")).containsExactly("id")
        assertThat(schema.columnTypes("baseline_held").keys).containsExactly(
            "id", "iccid_hash", "kind", "plmn", "metric", "cluster", "value_a", "value_b", "value_c", "tainted",
            "waiting_for",
        )
        sqlite.query("SELECT COUNT(*) FROM area_learning").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(0)
        }
        sqlite.query("SELECT COUNT(*) FROM baseline_held").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(0)
        }
        // No other row changed.
        sqlite.query("SELECT COUNT(*) FROM analyzer_history").use {
            it.moveToFirst()
            assertThat(it.getInt(0)).isEqualTo(1)
        }
        sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_SCHEMA_VERSION}'").use {
            it.moveToFirst()
            assertThat(it.getString(0)).isEqualTo(NightJarDatabase.VERSION.toString())
        }
        sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_CREATED_MS}'").use {
            it.moveToFirst()
            assertThat(it.getString(0)).isEqualTo("1234")
        }
        // The new tables work. A day is one row for each SIM, area and day. A held sample has its own ID.
        val day = "INSERT INTO area_learning (iccid_hash, area_key, day) VALUES ('sim-a', 'gps:ezs42', 20000)"
        sqlite.execSQL(day)
        assertThat(runCatching { sqlite.execSQL(day) }.isFailure).isTrue()
        val held = "INSERT INTO baseline_held (id, iccid_hash, kind, plmn, metric, cluster, value_a, value_b, " +
            "value_c, tainted, waiting_for) VALUES (%d, 'sim-a', 0, '001-01', 'si_rereads_per_hour', NULL, 1, 2, 0, " +
            "0, '7,8')"
        sqlite.execSQL(String.format(held, 1))
        sqlite.execSQL(String.format(held, 2))
        assertThat(runCatching { sqlite.execSQL(String.format(held, 1)) }.isFailure).isTrue()
    }

    @Test
    fun versionEightMovesToNineWithTheCellDayAndTowerStateTablesAndFillsTheDays() = runTest {
        val savedZone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
        try {
            val day = 24 * 3_600_000L
            makeOldFile(version = 8) { old ->
                val insert = "INSERT INTO cell_sightings (ts_ms, cell_key, role) VALUES (%d, '%s', 'serving')"
                // Cell A: two sightings on day 100, one on day 101. Cell B: one on day 100. One row before the epoch.
                old.execSQL(String.format(insert, 100 * day + 5_000L, "lte:001-01:1:100"))
                old.execSQL(String.format(insert, 100 * day + 9_000L, "lte:001-01:1:100"))
                old.execSQL(String.format(insert, 101 * day + 1_000L, "lte:001-01:1:100"))
                old.execSQL(String.format(insert, 100 * day + 7_000L, "lte:001-01:1:200"))
                old.execSQL(String.format(insert, -5L, "lte:001-01:1:300"))
            }
            val db = openWithForeignKeys()
            val sqlite = db.openHelper.writableDatabase
            assertThat(sqlite.version).isEqualTo(NightJarDatabase.VERSION)
            val schema = SchemaInspector { sqlite.query(it) }
            assertThat(schema.tables()).containsAtLeast("cell_days", "tower_states")
            assertThat(schema.primaryKey("cell_days")).containsExactly("cell_key", "day").inOrder()
            assertThat(schema.columnTypes("cell_days").keys).containsExactly("cell_key", "day", "ts_ms")
            assertThat(schema.primaryKey("tower_states")).containsExactly("cell_key")
            assertThat(schema.columnTypes("tower_states").keys)
                .containsExactly("cell_key", "state", "set_by", "area_key", "set_ms")
            // The days come from the stored sightings: two for cell A, one for cell B, none before the epoch.
            sqlite.query("SELECT cell_key, day, ts_ms FROM cell_days ORDER BY cell_key, day").use {
                assertThat(it.count).isEqualTo(3)
                it.moveToFirst()
                assertThat(it.getString(0)).isEqualTo("lte:001-01:1:100")
                assertThat(it.getLong(1)).isEqualTo(100L)
                assertThat(it.getLong(2)).isEqualTo(100 * day + 5_000L)
                it.moveToNext()
                assertThat(it.getLong(1)).isEqualTo(101L)
                it.moveToNext()
                assertThat(it.getString(0)).isEqualTo("lte:001-01:1:200")
            }
            sqlite.query("SELECT COUNT(*) FROM tower_states").use {
                it.moveToFirst()
                assertThat(it.getInt(0)).isEqualTo(0)
            }
            // No other row changed.
            sqlite.query("SELECT COUNT(*) FROM cell_sightings").use {
                it.moveToFirst()
                assertThat(it.getInt(0)).isEqualTo(5)
            }
            sqlite.query("SELECT start_ms FROM monitoring_gaps").use { assertThat(it.count).isEqualTo(1) }
            sqlite.query("SELECT value FROM schema_meta WHERE key = '${SchemaMetaRow.KEY_SCHEMA_VERSION}'").use {
                it.moveToFirst()
                assertThat(it.getString(0)).isEqualTo(NightJarDatabase.VERSION.toString())
            }
            // The tower state is written once for each cell.
            val state = "INSERT INTO tower_states (cell_key, state, set_by, area_key, set_ms) " +
                "VALUES ('lte:001-01:1:100', 'untrusted', 'app', NULL, 1)"
            sqlite.execSQL(state)
            assertThat(runCatching { sqlite.execSQL(state) }.isFailure).isTrue()
        } finally {
            java.util.TimeZone.setDefault(savedZone)
        }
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
