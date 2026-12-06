package dev.nightjar.mast.store.db

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith

/**
 * Every table of the database has one retention entry: an age window, a size cap, or an explicit
 * "persistent", "until the user deletes" or "never written" entry.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SchemaRetentionTest {
    private lateinit var room: NightJarDatabase
    private lateinit var schema: SchemaInspector

    @Before
    fun setUp() {
        room = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        schema = SchemaInspector { room.openHelper.readableDatabase.query(it) }
    }

    @After
    fun tearDown() = room.close()

    @Test
    fun everyTableHasExactlyOneRetentionEntry() {
        assertThat(SchemaRetention.byTable.keys).containsExactlyElementsIn(schema.tables())
    }

    @Test
    fun everyTableOfTheSchemaTextHasARetentionEntry() {
        val ddl = SchemaInspector.platformDatabase(SchemaFiles.ddl)
        try {
            val tables = SchemaInspector { ddl.rawQuery(it, null) }.tables()
            assertThat(SchemaRetention.byTable.keys).containsExactlyElementsIn(tables)
        } finally {
            ddl.close()
        }
    }

    @Test
    fun everyWindowUsesAnExistingEpochMillisecondColumn() {
        SchemaRetention.byTable.forEach { (table, retention) ->
            if (retention is TableRetention.Window) {
                val type = schema.columnTypes(table)[retention.timeColumn]
                assertWithMessage("time column ${retention.timeColumn} of $table").that(type).isEqualTo("INTEGER")
                assertWithMessage("time column ${retention.timeColumn} of $table")
                    .that(retention.timeColumn).endsWith("_ms")
            }
        }
    }

    @Test
    fun defaultWindowsMatchTheRetentionTable() {
        val days = SchemaRetention.byTable.mapNotNull { (table, retention) ->
            (retention as? TableRetention.Window)?.let { table to it.days }
        }.toMap()
        listOf(
            "events", "raw_frames", "cell_samples", "neighbour_reports", "sib_neighbour_lists",
            "location_fixes", "modem_rates",
        ).forEach { assertWithMessage(it).that(days[it]).isEqualTo(7) }
        listOf(
            "cell_sample_rollups", "modem_rate_rollups", "net_type_spans", "modem_restarts",
            "monitoring_gaps", "cells", "cell_sightings", "downloads", "towers", "notifications",
            "replay_runs", "research_audit",
        ).forEach { assertWithMessage(it).that(days[it]).isEqualTo(90) }
    }

    @Test
    fun theDailyInfoCountsStayOneYearByTheirLastTime() {
        val retention = SchemaRetention.byTable.getValue("info_daily_counts") as TableRetention.Window
        assertThat(retention.days).isEqualTo(365)
        assertThat(retention.timeColumn).isEqualTo("end_ms")
        assertThat(retention.pinAware).isTrue()
        assertThat(SchemaRetention.INFO_DETAIL_DAYS).isEqualTo(7)
    }

    @Test
    fun incidentLinkedCellsAndTowersAreKept() {
        listOf("cells", "towers").forEach { table ->
            val retention = SchemaRetention.byTable.getValue(table) as TableRetention.Window
            assertWithMessage(table).that(retention.keepsIncidentLinked).isTrue()
            assertWithMessage(table).that(retention.timeColumn).isEqualTo("last_seen_ms")
        }
    }

    @Test
    fun incidentsAndUserRecordsStayUntilTheUserDeletesThem() {
        listOf(
            "incidents", "incident_sims", "incident_cells", "incident_gates", "incident_actions", "findings",
            "finding_evidence", "pins", "pinned_events", "data_packs", "tile_boxes", "map_regions", "mutes", "exports",
            "corpus_traces", "corpus_results", "wipe_log",
        ).forEach { assertWithMessage(it).that(SchemaRetention.byTable[it]).isEqualTo(TableRetention.UntilUserDeletes) }
    }

    @Test
    fun controlStateAndLearnedHistoryArePersistent() {
        listOf(
            "baselines", "baseline_held", "area_learning", "analyzer_state", "analyzer_history", "policy_state",
            "policy_overrides",
            "tower_states", "policy_triggers", "desired_state", "journal", "backups", "sims", "schema_meta", "two_g_presence",
            "wifi_familiar",
        ).forEach { assertWithMessage(it).that(SchemaRetention.byTable[it]).isEqualTo(TableRetention.Persistent) }
    }

    @Test
    fun unpinnedSlicesHaveASizeCapAndTowerPacksAreNeverWritten() {
        assertThat(SchemaRetention.byTable["raw_slices"])
            .isEqualTo(TableRetention.SizeCap(SchemaRetention.RAW_SLICE_CAP_BYTES))
        assertThat(SchemaRetention.RAW_SLICE_CAP_BYTES).isEqualTo(500L * 1024 * 1024)
        assertThat(SchemaRetention.byTable["tower_packs"]).isEqualTo(TableRetention.NeverWritten)
    }

    @Test
    fun everyAgeAndSizeEntryIsPinAware() {
        val bounded = SchemaRetention.byTable.filterValues { it is TableRetention.Window || it is TableRetention.SizeCap }
        // 22 age windows (the arrival rows, the daily Info counts and the cell days included) and the
        // capture-slice size cap.
        assertThat(bounded).hasSize(23)
        bounded.forEach { (table, retention) ->
            val pinAware = when (retention) {
                is TableRetention.Window -> retention.pinAware
                is TableRetention.SizeCap -> retention.pinAware
                else -> false
            }
            assertWithMessage("pin-aware $table").that(pinAware).isTrue()
        }
    }

    @Test
    fun pinAwareIsOnUnlessTurnedOff() {
        assertThat(TableRetention.Window("ts_ms", 7).pinAware).isTrue()
        assertThat(TableRetention.SizeCap(1).pinAware).isTrue()
        assertThat(TableRetention.Window("ts_ms", 7, pinAware = false).pinAware).isFalse()
        assertThat(TableRetention.SizeCap(1, pinAware = false).pinAware).isFalse()
    }

    @Test
    fun invalidRetentionValuesAreRefused() {
        assertFailsWith<IllegalArgumentException> { TableRetention.Window("ts_ms", 0) }
        assertFailsWith<IllegalArgumentException> { TableRetention.Window("ts_ms", -1) }
        assertFailsWith<IllegalArgumentException> { TableRetention.Window(" ", 7) }
        assertFailsWith<IllegalArgumentException> { TableRetention.SizeCap(0) }
        assertFailsWith<IllegalArgumentException> { TableRetention.SizeCap(-1) }
    }
}
