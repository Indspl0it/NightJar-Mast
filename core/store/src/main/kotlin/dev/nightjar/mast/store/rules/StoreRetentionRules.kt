package dev.nightjar.mast.store.rules

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.ElementsIntoSet
import dev.nightjar.mast.store.api.RetentionRule
import dev.nightjar.mast.store.db.SchemaRetention
import dev.nightjar.mast.store.db.TableRetention
import kotlin.time.Duration.Companion.days

/**
 * The retention rules for the history tables that the store itself writes.
 *
 * The window and the time column of each rule come from [SchemaRetention], so the schema record
 * and the rule that runs cannot disagree. Every rule is pin-aware: rows inside a pin stay at any
 * age. The executor adds the other protections (open incidents, holds, cells and towers that an
 * incident names).
 *
 * Tables:
 * - `raw_frames`: 7 days by `ts_ms`.
 * - `cells`: 90 days by `last_seen_ms`. Cells that an incident names stay.
 * - `cell_sightings`: 90 days by `ts_ms`.
 * - `cell_days`: 1 year by `ts_ms`. One row for each cell and calendar day, so a known tower stays known.
 * - `towers`: 90 days by `last_seen_ms`. Only rows of source `own` have this time: rows from a
 *   data pack have no own sighting time, so the rule never deletes them (a pack leaves with its
 *   pack). Towers that an incident names stay.
 * - `info_daily_counts`: 1 year by `end_ms`. The retention executor adds an Info incident to a row
 *   here when the 7 days of its full detail end.
 * - `notifications`, `research_audit`: 90 days by `ts_ms`.
 * - `replay_runs`: 90 days by `created_ms`.
 * - `arrival_entries`, `downloads`: 90 days by `ts_ms`. Without a rule the arrival rows (place names)
 *   and the download log would stay for ever.
 */
object StoreRetentionRules {

    /** The tables that this file gives a rule for, in run order. */
    val TABLES: List<String> = listOf(
        "raw_frames",
        "cells",
        "cell_sightings",
        "cell_days",
        "towers",
        "notifications",
        "replay_runs",
        "research_audit",
        "arrival_entries",
        "downloads",
        "info_daily_counts",
    )

    /**
     * One pin-aware rule per table of [TABLES], with the window of [SchemaRetention]. A table whose
     * schema entry is not an age window gets no rule; a unit test checks that every table has one.
     */
    val rules: Set<RetentionRule> = TABLES.mapNotNullTo(LinkedHashSet()) { table -> ruleFor(table) }

    /** The rule for [table] from its schema window, or null when the schema does not age the table. */
    fun ruleFor(table: String): RetentionRule? {
        val window = SchemaRetention.byTable[table] as? TableRetention.Window ?: return null
        return RetentionRule(
            table = table,
            timeColumn = window.timeColumn,
            window = window.days.days,
            pinAware = true,
        )
    }
}

/** Adds the store rules to the multibound set that the daily retention job reads. */
@Module
@InstallIn(SingletonComponent::class)
object StoreRetentionRulesModule {

    @Provides
    @ElementsIntoSet
    fun storeRetentionRules(): Set<RetentionRule> = StoreRetentionRules.rules
}
