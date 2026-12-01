package dev.nightjar.mast.recorder.budget

import dev.nightjar.mast.core.api.service.platform.PrefCodec
import dev.nightjar.mast.core.api.service.platform.PrefKey
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * The Keep history settings: how long raw samples and rollups stay. Only the listed choices are
 * valid. Any other stored value reads as the default.
 */
object KeepHistoryPrefs {
    /** Days that raw recorder rows stay. */
    val RAW_DAYS: PrefKey<Int> = PrefKey("recorder.keep_raw_days", DEFAULT_RAW_DAYS, PrefCodec.INT)

    /** Days that rollups stay. */
    val ROLLUP_DAYS: PrefKey<Int> = PrefKey("recorder.keep_rollup_days", DEFAULT_ROLLUP_DAYS, PrefCodec.INT)

    /** The raw choices, in days. */
    val RAW_CHOICES: List<Int> = listOf(3, 7, 14, 30)

    /** The rollup choices, in days. */
    val ROLLUP_CHOICES: List<Int> = listOf(30, 90, 180, 365)

    const val DEFAULT_RAW_DAYS: Int = 7
    const val DEFAULT_ROLLUP_DAYS: Int = 90

    /** [days] when it is a raw choice, otherwise the default. */
    fun rawDays(days: Int): Int = if (days in RAW_CHOICES) days else DEFAULT_RAW_DAYS

    /** [days] when it is a rollup choice, otherwise the default. */
    fun rollupDays(days: Int): Int = if (days in ROLLUP_CHOICES) days else DEFAULT_ROLLUP_DAYS
}

/**
 * The storage categories of the recorder, with their size caps. Pinned incident data and log
 * slices are not in a category: the recorder never trims them.
 *
 * @property key a stable lower-case key.
 * @property tables the tables of the category.
 * @property capBytes the default size cap.
 */
enum class RecorderCategory(val key: String, val tables: List<String>, val capBytes: Long) {
    EVENTS("events", listOf("events"), 300 * MB),
    SIGNAL("signal", listOf("cell_samples", "neighbour_reports", "sib_neighbour_lists"), 120 * MB),
    ACTIVITY("activity", listOf("location_fixes", "modem_rates", "net_type_spans"), 50 * MB),
    ROLLUPS("rollups", listOf("cell_sample_rollups", "modem_rate_rollups"), 60 * MB),
    ;

    /** The retention window of the category for the given settings. */
    fun window(rawDays: Int, rollupDays: Int): Duration = when (this) {
        ROLLUPS -> KeepHistoryPrefs.rollupDays(rollupDays).days
        else -> KeepHistoryPrefs.rawDays(rawDays).days
    }
}

private const val MB: Long = 1_000_000L

/**
 * One retention rule of a recorder table. The app turns each rule into a store retention rule.
 *
 * @property table the table.
 * @property timeColumn the column with the row time in wall-clock milliseconds.
 * @property window how long rows stay.
 * @property pinAware true when rows inside an incident pin stay whatever their age.
 * @property capBytes the size cap of the table's category, or null for tables without a cap.
 */
data class RecorderRetentionRule(
    val table: String,
    val timeColumn: String,
    val window: Duration,
    val pinAware: Boolean,
    val capBytes: Long?,
)

/** The retention rules of every recorder table, from the capture table. */
object RecorderRetention {
    /** Tables with a fixed 90-day window, and their time columns. */
    private val FIXED_90_DAYS: List<Pair<String, String>> = listOf(
        "net_type_spans" to "start_ms",
        "modem_restarts" to "ts_ms",
        "monitoring_gaps" to "start_ms",
        "cells" to "last_seen_ms",
    )

    private val TIME_COLUMNS: Map<String, String> = mapOf(
        "events" to "ts_ms",
        "cell_samples" to "ts_ms",
        "neighbour_reports" to "ts_ms",
        "sib_neighbour_lists" to "ts_ms",
        "location_fixes" to "ts_ms",
        "modem_rates" to "ts_ms",
        "cell_sample_rollups" to "minute_ms",
        "modem_rate_rollups" to "minute_ms",
    )

    /**
     * The rules for the Keep history settings [rawDays] and [rollupDays]. Values that are not a
     * listed choice read as the defaults. Raw rows inside a pin stay. Rollups have no pins.
     */
    fun rules(rawDays: Int, rollupDays: Int): List<RecorderRetentionRule> {
        val categoryRules = RecorderCategory.entries.flatMap { category ->
            category.tables.mapNotNull { table ->
                // Tables with a fixed window (network type spans) come from the fixed list.
                val column = TIME_COLUMNS[table] ?: return@mapNotNull null
                RecorderRetentionRule(
                    table = table,
                    timeColumn = column,
                    window = category.window(rawDays, rollupDays),
                    pinAware = category != RecorderCategory.ROLLUPS,
                    capBytes = category.capBytes,
                )
            }
        }
        val fixedRules = FIXED_90_DAYS
            .filter { (table, _) -> categoryRules.none { it.table == table } }
            .map { (table, column) ->
                RecorderRetentionRule(table, column, FIXED_WINDOW, pinAware = true, capBytes = null)
            }
        return categoryRules + fixedRules
    }

    private val FIXED_WINDOW: Duration = 90.days
}
