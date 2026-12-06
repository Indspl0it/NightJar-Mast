package dev.nightjar.mast.store.db

/**
 * How rows leave one table. Every table of the database has exactly one entry in
 * [SchemaRetention.byTable].
 *
 * Rows inside a pin (an incident window or a range the user pinned) and rows pinned to an incident
 * are never deleted by age or by size. Every [Window] and [SizeCap] entry of the schema is
 * pin-aware.
 */
sealed interface TableRetention {

    /**
     * Rows older than [days] by [timeColumn] (UTC epoch ms) are deleted. When [keepsIncidentLinked]
     * is true, rows that an existing incident refers to are kept at any age. When [pinAware] is
     * true, rows inside a pin are kept at any age.
     */
    data class Window(
        val timeColumn: String,
        val days: Int,
        val keepsIncidentLinked: Boolean = false,
        val pinAware: Boolean = true,
    ) : TableRetention {
        init {
            require(timeColumn.isNotBlank()) { "A retention window needs a time column" }
            require(days > 0) { "A retention window must be at least one day" }
        }
    }

    /**
     * Rows (and their files) are deleted oldest first while their total size is above [bytes]. When
     * [pinAware] is true, pinned rows are never deleted and do not count toward the cap.
     */
    data class SizeCap(val bytes: Long, val pinAware: Boolean = true) : TableRetention {
        init {
            require(bytes > 0) { "A size cap must be positive" }
        }
    }

    /** Kept for the life of the install. Only the full history wipe or an uninstall removes rows. */
    data object Persistent : TableRetention

    /** Kept until the user deletes the rows (or the owning item) in the app. */
    data object UntilUserDeletes : TableRetention

    /** The table stays in the frozen schema, but no current feature writes to it. */
    data object NeverWritten : TableRetention
}

/**
 * The default retention of every table in schema version 1.
 *
 * Each retention owner contributes the rule that runs; this map is the schema-level record that no
 * table is forgotten. A unit test checks that it names exactly the tables of the database and that
 * every time column exists.
 */
object SchemaRetention {

    private const val SHORT_DAYS = 7
    private const val LONG_DAYS = 90

    /** How long the daily count of aged-out Info incidents stays: 1 year. */
    const val INFO_DAILY_COUNT_DAYS = 365

    /** How long the calendar days of a cell stay: 1 year. */
    const val CELL_DAYS_DAYS = 365

    /** How long the full detail of an Info incident stays: 7 days. */
    const val INFO_DETAIL_DAYS = 7

    /** Size cap of unpinned capture slices: 500 MiB. */
    const val RAW_SLICE_CAP_BYTES: Long = 500L * 1024 * 1024

    private fun short(column: String) = TableRetention.Window(column, SHORT_DAYS)

    private fun long(column: String) = TableRetention.Window(column, LONG_DAYS)

    val byTable: Map<String, TableRetention> = mapOf(
        // core, events and raw evidence
        "schema_meta" to TableRetention.Persistent,
        "sims" to TableRetention.Persistent,
        "events" to short("ts_ms"),
        "raw_frames" to short("ts_ms"),
        "raw_slices" to TableRetention.SizeCap(RAW_SLICE_CAP_BYTES),
        "pins" to TableRetention.UntilUserDeletes,
        "pinned_events" to TableRetention.UntilUserDeletes,
        // incidents and findings (replay findings go with their replay run)
        // An incident stays until the user deletes it. The one exception is an Info incident that was
        // never above info: the retention executor keeps its detail for 7 days, then adds it to a row
        // of `info_daily_counts` and deletes it. That row stays 1 year.
        "incidents" to TableRetention.UntilUserDeletes,
        "info_daily_counts" to TableRetention.Window("end_ms", INFO_DAILY_COUNT_DAYS),
        "incident_sims" to TableRetention.UntilUserDeletes,
        "incident_cells" to TableRetention.UntilUserDeletes,
        "incident_gates" to TableRetention.UntilUserDeletes,
        "incident_actions" to TableRetention.UntilUserDeletes,
        "findings" to TableRetention.UntilUserDeletes,
        "finding_evidence" to TableRetention.UntilUserDeletes,
        // radio history
        "cells" to TableRetention.Window("last_seen_ms", LONG_DAYS, keepsIncidentLinked = true),
        "cell_sightings" to long("ts_ms"),
        // One row for each cell and calendar day. The known-towers count needs a year of days.
        "cell_days" to TableRetention.Window("ts_ms", CELL_DAYS_DAYS),
        "cell_samples" to short("ts_ms"),
        "cell_sample_rollups" to long("minute_ms"),
        "neighbour_reports" to short("ts_ms"),
        "sib_neighbour_lists" to short("ts_ms"),
        "location_fixes" to short("ts_ms"),
        "modem_rates" to short("ts_ms"),
        "modem_rate_rollups" to long("minute_ms"),
        "modem_restarts" to long("ts_ms"),
        "monitoring_gaps" to long("start_ms"),
        "net_type_spans" to long("start_ms"),
        "two_g_presence" to TableRetention.Persistent,
        "wifi_familiar" to TableRetention.Persistent,
        // public data
        "tower_packs" to TableRetention.NeverWritten,
        "towers" to TableRetention.Window("last_seen_ms", LONG_DAYS, keepsIncidentLinked = true),
        // The app's untrusted mark never clears by itself. Only the user removes it.
        "tower_states" to TableRetention.Persistent,
        "data_packs" to TableRetention.UntilUserDeletes,
        "tile_boxes" to TableRetention.UntilUserDeletes,
        "map_regions" to TableRetention.UntilUserDeletes,
        "downloads" to long("ts_ms"),
        // control state
        "baselines" to TableRetention.Persistent,
        "baseline_held" to TableRetention.Persistent,
        "area_learning" to TableRetention.Persistent,
        "analyzer_state" to TableRetention.Persistent,
        "analyzer_history" to TableRetention.Persistent,
        "policy_state" to TableRetention.Persistent,
        "policy_overrides" to TableRetention.Persistent,
        "policy_triggers" to TableRetention.Persistent,
        "desired_state" to TableRetention.Persistent,
        "journal" to TableRetention.Persistent,
        "backups" to TableRetention.Persistent,
        // activity logs
        "notifications" to long("ts_ms"),
        "mutes" to TableRetention.UntilUserDeletes,
        "exports" to TableRetention.UntilUserDeletes,
        "replay_runs" to long("created_ms"),
        "corpus_traces" to TableRetention.UntilUserDeletes,
        "corpus_results" to TableRetention.UntilUserDeletes,
        "research_audit" to long("ts_ms"),
        "wipe_log" to TableRetention.UntilUserDeletes,
        // travel (schema version 2)
        "arrival_entries" to long("ts_ms"),
    )
}
