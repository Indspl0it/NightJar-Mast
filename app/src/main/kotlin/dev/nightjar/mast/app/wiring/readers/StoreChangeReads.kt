package dev.nightjar.mast.app.wiring.readers

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.radio.TableChanges
import dev.nightjar.mast.store.radio.tableChanges
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import javax.inject.Singleton

/** Binds [TableChanges] of the store, so that readers read again when a table changes. */
@Module
@InstallIn(SingletonComponent::class)
object StoreChangesModule {
    @Provides
    @Singleton
    fun tableChanges(db: NightJarDatabase): TableChanges = db.tableChanges()
}

/**
 * The tables that the store read models read. A change of one of them reads the model again.
 *
 * Each set holds the tables of the SQL of the store classes that the reader calls. A test
 * (`ReadTablesCoverageTest`) reads those SQL sources and fails when a table is missing, so a new
 * query on a new table cannot leave a reader without its refresh.
 */
internal object ReadTables {
    val INCIDENT: Set<String> = setOf(
        "incidents",
        "incident_sims",
        "incident_cells",
        "incident_gates",
        "incident_actions",
        "findings",
        "journal",
    )
    val JOURNAL: Set<String> = setOf("journal", "backups") + INCIDENT
    val SAMPLES: Set<String> = setOf("cell_samples", "cell_sample_rollups", "net_type_spans", "monitoring_gaps", "sims")
    val CELLS: Set<String> = setOf("cells", "cell_sightings", "cell_days")
    /** The tower tables, the calendar days of the cells and the stored tower states (the app's untrusted marks). */
    val TOWERS: Set<String> = setOf("towers", "tower_packs", "cells", "cell_sightings", "cell_days", "tower_states")
    /** The map tower list: the tower and cell tables and the SIM table, not the sample tables (a sample of a listed cell changes nothing in the list). */
    val TOWER_LIST: Set<String> = TOWERS + setOf("sims")
    val WEEK: Set<String> = SAMPLES + INCIDENT + CELLS
    val TIMELINE: Set<String> = SAMPLES + INCIDENT + setOf("arrival_entries", "modem_restarts")

    /**
     * The tables that wake the read of a day that is settled (before yesterday): the raw samples and
     * the rollups are left out, because a settled day does not take new samples.
     */
    val TIMELINE_SETTLED_DAY: Set<String> = TIMELINE - setOf("cell_samples", "cell_sample_rollups")
    /** The tables that force a full re-read of the 24-hour chart. Records are added in memory. */
    val RATE_DAY: Set<String> = setOf("monitoring_gaps")
    val RADIO_SAMPLES: Set<String> = setOf("cell_samples", "cell_sample_rollups")
    /** The signal chart: the samples and the gaps that end a held sample. */
    val RADIO_STEPS: Set<String> = RADIO_SAMPLES + setOf("monitoring_gaps")
    val BASELINES: Set<String> = setOf("baselines", "sims")
}

/**
 * One wake-up flow of the table changes and [alsoOn]. A wake-up that arrives while the reader is busy
 * replaces the one that waits, and the senders never suspend, so a burst of changes costs one more
 * read and no more. A probe in a test showed that `merge(...).conflate()` let the second of two quick changes through late, as a third read.
 */
internal fun wakeUps(changes: Flow<Unit>, alsoOn: Flow<Unit>): Flow<Unit> = channelFlow {
    launch { changes.collect { trySend(Unit) } }
    launch { alsoOn.collect { trySend(Unit) } }
}.conflate()

/**
 * A flow of [read] that reads once when it is collected and again after each change of one of
 * [tables] (the Room invalidation tracker tells the app), and after each value of [alsoOn], for a
 * read that also depends on the clock or on an app event. It emits only changes. A read that has
 * started always completes: changes that arrive meanwhile merge into one more read after it. A read that
 * fails ends the flow with the failure, so a collector sees it and decides, as with a DAO flow.
 * No timer runs.
 */
internal fun <T> TableChanges.reads(
    tables: Set<String>,
    alsoOn: Flow<Unit> = emptyFlow(),
    read: suspend () -> T,
): Flow<T> = wakeUps(observe(tables), alsoOn)
    .map {
        try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w("StoreChangeReads", "A store read failed (${e.javaClass.simpleName}); the flow ends with the failure.")
            throw e
        }
    }
    .distinctUntilChanged()
