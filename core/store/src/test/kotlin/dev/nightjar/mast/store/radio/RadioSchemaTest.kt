package dev.nightjar.mast.store.radio

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.google.common.truth.Truth.assertWithMessage
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The radio-history entities make the same tables as the frozen schema DDL: the same columns in
 * the same order with the same types, null rules and defaults, the same primary keys, the same
 * named indexes and the same foreign keys.
 *
 * Two differences are allowed:
 * - Room makes every primary-key column `NOT NULL`. The DDL does not always say `NOT NULL` there,
 *   but a null key is never written.
 * - Row-id keys use `autoGenerate`, so Room adds `AUTOINCREMENT`. PRAGMA output does not show it.
 */
@RunWith(RobolectricTestRunner::class)
class RadioSchemaTest {
    private lateinit var room: RadioTestDatabase
    private lateinit var ddl: SQLiteDatabase

    @Before
    fun setUp() {
        room = RadioTestDatabase.create()
        ddl = SQLiteDatabase.create(null)
        RADIO_DDL.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { ddl.execSQL(it) }
    }

    @After
    fun tearDown() {
        room.close()
        ddl.close()
    }

    @Test
    fun everyRadioTableMatchesTheDdl() {
        RADIO_TABLES.forEach { table ->
            assertWithMessage("columns of $table").that(roomColumns(table)).isEqualTo(ddlColumns(table))
            assertWithMessage("indexes of $table").that(indexes(table) { roomQuery(it) })
                .isEqualTo(indexes(table) { ddlQuery(it) })
            assertWithMessage("foreign keys of $table").that(foreignKeys(table) { roomQuery(it) })
                .isEqualTo(foreignKeys(table) { ddlQuery(it) })
        }
    }

    @Test
    fun theDdlHasNoOtherRadioTables() {
        // Android adds android_metadata to every database it opens, and SQLite adds sqlite_sequence
        // for AUTOINCREMENT keys. Neither comes from the DDL, the same as in SchemaInspector.
        val ddlTables = ddlQuery(
            "SELECT name FROM sqlite_master WHERE type = 'table' " +
                "AND name NOT IN ('android_metadata', 'sqlite_sequence') ORDER BY name",
        ).rows { getString(0) }
        assertWithMessage("radio tables").that(ddlTables).containsExactlyElementsIn(RADIO_TABLES)
    }

    private fun roomQuery(sql: String): Cursor = room.openHelper.readableDatabase.query(sql)

    private fun ddlQuery(sql: String): Cursor = ddl.rawQuery(sql, null)

    /** One string per column: name, type, not null, default and primary-key position. */
    private fun columns(table: String, query: (String) -> Cursor): List<String> =
        query("PRAGMA table_info($table)").rows {
            val name = getString(getColumnIndexOrThrow("name"))
            val type = getString(getColumnIndexOrThrow("type")).uppercase()
            var notNull = getInt(getColumnIndexOrThrow("notnull"))
            val default = getString(getColumnIndexOrThrow("dflt_value"))
            val pk = getInt(getColumnIndexOrThrow("pk"))
            // Allowed difference: the null rule of a primary-key column is not compared.
            if (pk > 0) notNull = 0
            "$name $type notnull=$notNull default=$default pk=$pk"
        }

    private fun roomColumns(table: String) = columns(table, ::roomQuery)

    private fun ddlColumns(table: String) = columns(table, ::ddlQuery)

    /** Named indexes (made by CREATE INDEX) with their uniqueness and columns. */
    private fun indexes(table: String, query: (String) -> Cursor): Set<String> {
        val named = query("PRAGMA index_list($table)").rows {
            val origin = getString(getColumnIndexOrThrow("origin"))
            if (origin == "c") {
                getString(getColumnIndexOrThrow("name")) to getInt(getColumnIndexOrThrow("unique"))
            } else {
                null
            }
        }.filterNotNull()
        return named.map { (name, unique) ->
            val cols = query("PRAGMA index_info($name)").rows { getString(getColumnIndexOrThrow("name")) }
            "$name unique=$unique (${cols.joinToString()})"
        }.toSet()
    }

    private fun foreignKeys(table: String, query: (String) -> Cursor): Set<String> =
        query("PRAGMA foreign_key_list($table)").rows {
            val parent = getString(getColumnIndexOrThrow("table"))
            val from = getString(getColumnIndexOrThrow("from"))
            val to = getString(getColumnIndexOrThrow("to"))
            val onDelete = getString(getColumnIndexOrThrow("on_delete"))
            val onUpdate = getString(getColumnIndexOrThrow("on_update"))
            "$from -> $parent($to) delete=$onDelete update=$onUpdate"
        }.toSet()

    private fun <T> Cursor.rows(read: Cursor.() -> T): List<T> = use {
        val out = ArrayList<T>()
        while (moveToNext()) out += read()
        out
    }

    private companion object {
        val RADIO_TABLES = listOf(
            "cells", "cell_sightings", "cell_samples", "cell_sample_rollups", "neighbour_reports",
            "sib_neighbour_lists", "location_fixes", "modem_rates",
            "modem_rate_rollups", "modem_restarts", "monitoring_gaps", "net_type_spans", "two_g_presence",
            "wifi_familiar",
        ).sorted()

        /** The radio-history block of the frozen schema, copied without its comments. */
        const val RADIO_DDL = """
CREATE TABLE cells (
  cell_key         TEXT PRIMARY KEY,
  net_type         TEXT    NOT NULL,
  mcc              INTEGER,
  mnc              INTEGER,
  tac_lac          INTEGER,
  cid              INTEGER,
  pci              INTEGER,
  arfcn            INTEGER,
  band             TEXT,
  first_seen_ms    INTEGER NOT NULL,
  last_seen_ms     INTEGER NOT NULL,
  serving_count    INTEGER NOT NULL DEFAULT 0,
  neighbour_count  INTEGER NOT NULL DEFAULT 0,
  approx_lat       REAL,
  approx_lon       REAL,
  approx_acc_m     REAL,
  last_rsrp        REAL,
  incident_count   INTEGER NOT NULL DEFAULT 0,
  tower_listed     INTEGER);
CREATE INDEX idx_cells_last_seen ON cells(last_seen_ms);
CREATE INDEX idx_cells_plmn_tac  ON cells(mcc, mnc, tac_lac);
CREATE INDEX idx_cells_pci_arfcn ON cells(pci, arfcn);

CREATE TABLE cell_sightings (
  id          INTEGER PRIMARY KEY,
  ts_ms       INTEGER NOT NULL,
  sim_id      INTEGER REFERENCES sims(id),
  cell_key    TEXT    NOT NULL,
  role        TEXT    NOT NULL,
  rsrp        REAL,
  lat         REAL,
  lon         REAL,
  acc_m       REAL);
CREATE INDEX idx_cell_sightings_cell_ts ON cell_sightings(cell_key, ts_ms);
CREATE INDEX idx_cell_sightings_ts      ON cell_sightings(ts_ms);

CREATE TABLE cell_samples (
  id          INTEGER PRIMARY KEY,
  ts_ms       INTEGER NOT NULL,
  sim_id      INTEGER NOT NULL REFERENCES sims(id),
  net_type    TEXT    NOT NULL,
  band        TEXT,
  arfcn       INTEGER,
  pci         INTEGER,
  cell_key    TEXT,
  tac         INTEGER,
  rsrp        REAL,
  rsrq        REAL,
  sinr        REAL,
  ta          INTEGER,
  nr_state    TEXT,
  screen_on   INTEGER NOT NULL);
CREATE INDEX idx_cell_samples_sim_ts ON cell_samples(sim_id, ts_ms);

CREATE TABLE cell_sample_rollups (
  sim_id        INTEGER NOT NULL REFERENCES sims(id),
  minute_ms     INTEGER NOT NULL,
  cell_key      TEXT,
  net_type      TEXT,
  net_type_seconds   TEXT    NOT NULL,
  rsrp_min REAL, rsrp_mean REAL, rsrp_max REAL,
  rsrq_min REAL, rsrq_mean REAL, rsrq_max REAL,
  sinr_min REAL, sinr_mean REAL, sinr_max REAL,
  ta_min INTEGER, ta_max INTEGER,
  sample_count  INTEGER NOT NULL,
  PRIMARY KEY (sim_id, minute_ms));

CREATE TABLE neighbour_reports (
  id               INTEGER PRIMARY KEY,
  ts_ms            INTEGER NOT NULL,
  sim_id           INTEGER NOT NULL REFERENCES sims(id),
  serving_cell_key TEXT,
  neighbours       BLOB    NOT NULL);
CREATE INDEX idx_neighbour_reports_sim_ts ON neighbour_reports(sim_id, ts_ms);

CREATE TABLE sib_neighbour_lists (
  id               INTEGER PRIMARY KEY,
  ts_ms            INTEGER NOT NULL,
  sim_id           INTEGER NOT NULL REFERENCES sims(id),
  serving_cell_key TEXT    NOT NULL,
  advertised       BLOB    NOT NULL);
CREATE INDEX idx_sib_lists_cell ON sib_neighbour_lists(serving_cell_key, ts_ms);

CREATE TABLE location_fixes (
  id        INTEGER PRIMARY KEY,
  ts_ms     INTEGER NOT NULL,
  lat       REAL    NOT NULL,
  lon       REAL    NOT NULL,
  acc_m     REAL,
  speed_mps REAL,
  provider  TEXT    NOT NULL,
  moving    INTEGER NOT NULL);
CREATE INDEX idx_location_ts ON location_fixes(ts_ms);

CREATE TABLE modem_rates (
  ts_ms     INTEGER NOT NULL,
  sim_id    INTEGER NOT NULL DEFAULT -1,
  msg_class TEXT    NOT NULL,
  count     INTEGER NOT NULL,
  bytes     INTEGER NOT NULL,
  PRIMARY KEY (ts_ms, msg_class, sim_id));

CREATE TABLE modem_rate_rollups (
  minute_ms INTEGER NOT NULL,
  sim_id    INTEGER NOT NULL DEFAULT -1,
  msg_class TEXT    NOT NULL,
  count     INTEGER NOT NULL,
  bytes     INTEGER NOT NULL,
  PRIMARY KEY (minute_ms, msg_class, sim_id));

CREATE TABLE modem_restarts (
  id               INTEGER PRIMARY KEY,
  ts_ms            INTEGER NOT NULL,
  reason           TEXT,
  ssr_count        INTEGER,
  cell_key         TEXT,
  crash_marker_ref INTEGER,
  event_id         INTEGER);
CREATE INDEX idx_modem_restarts_ts ON modem_restarts(ts_ms);

CREATE TABLE monitoring_gaps (
  id        INTEGER PRIMARY KEY,
  start_ms  INTEGER NOT NULL,
  end_ms    INTEGER,
  cause     TEXT    NOT NULL,
  sim_id    INTEGER);
CREATE INDEX idx_gaps_start ON monitoring_gaps(start_ms);

CREATE TABLE net_type_spans (
  id          INTEGER PRIMARY KEY,
  sim_id      INTEGER NOT NULL REFERENCES sims(id),
  start_ms    INTEGER NOT NULL,
  end_ms      INTEGER,
  net_type    TEXT    NOT NULL,
  nr_state    TEXT,
  cipher      TEXT,
  cell_key    TEXT);
CREATE INDEX idx_net_type_spans_sim_start ON net_type_spans(sim_id, start_ms);

CREATE TABLE two_g_presence (
  plmn             TEXT    NOT NULL,
  place_key        TEXT    NOT NULL,
  days_seen        INTEGER NOT NULL DEFAULT 0,
  first_day        INTEGER,
  last_day         INTEGER,
  sib_geran_seen   INTEGER NOT NULL DEFAULT 0,
  last_incident_ms INTEGER,
  PRIMARY KEY (plmn, place_key));

CREATE TABLE wifi_familiar (
  bssid_hash   TEXT    PRIMARY KEY,
  ssid_hash    TEXT    NOT NULL,
  days_seen    INTEGER NOT NULL DEFAULT 0,
  first_day    INTEGER NOT NULL,
  last_day     INTEGER NOT NULL);
CREATE INDEX idx_wifi_familiar_ssid ON wifi_familiar(ssid_hash);
"""
    }
}
