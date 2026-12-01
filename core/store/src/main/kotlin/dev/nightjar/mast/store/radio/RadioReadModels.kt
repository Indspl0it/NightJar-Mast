package dev.nightjar.mast.store.radio

import androidx.room.Dao
import androidx.room.Query
import androidx.room.RoomDatabase
import dev.nightjar.mast.store.api.CellHistory
import dev.nightjar.mast.store.api.CellHistoryDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.IncidentDao
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.TimelineDao
import dev.nightjar.mast.store.api.TimelineWindow
import dev.nightjar.mast.store.api.TowerDao
import dev.nightjar.mast.store.api.TowerRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest

/**
 * Emits one item once the observer of the named tables is registered, and then one item each
 * time any of the tables changes.
 *
 * The read models below combine DAOs of several table groups. They use this to know when to read.
 * The first item is the signal for the read at start. It comes after the observer is registered,
 * so a write after the first read never goes unseen. A caller must not add its own first item
 * (for example with `onStart`): that read can run before the observer exists and lose a write.
 */
fun interface TableChanges {
    fun observe(tables: Set<String>): Flow<Unit>
}

/** [TableChanges] from the Room invalidation tracker of [this] database. */
fun RoomDatabase.tableChanges(): TableChanges = TableChanges { tables ->
    invalidationTracker.createFlow(*tables.toTypedArray(), emitInitialState = true).map { }
}

/** Queries on tables of other groups that the radio read models need. */
@Dao
abstract class RadioReadModelQueries {
    /** Ids of every SIM, ascending. The timeline reads one strip per SIM. */
    @Query("SELECT id FROM sims ORDER BY id")
    abstract suspend fun simIds(): List<Long>
}

/**
 * Room implementation of [CellHistoryDao].
 *
 * It combines the radio DAOs with [IncidentDao] and [TowerDao] through their public interfaces,
 * so it does not depend on how the other table groups are stored.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomCellHistoryDao(
    private val cells: RoomCellDao,
    private val incidents: IncidentDao,
    private val towers: TowerDao,
    private val changes: TableChanges,
) : CellHistoryDao {

    override suspend fun history(cellKey: String, fromMs: Long, toMs: Long): CellHistory? {
        val cell = cells.cell(cellKey) ?: return null
        return CellHistory(
            cell = cell,
            sightings = cells.sightings(cellKey, fromMs, toMs),
            incidents = incidents.incidentsForCell(cellKey),
            tower = towerOf(cell),
        )
    }

    override fun observeHistory(cellKey: String, fromMs: Long, toMs: Long): Flow<CellHistory?> =
        changes.observe(HISTORY_TABLES)
            .mapLatest { history(cellKey, fromMs, toMs) }
            .distinctUntilChanged()

    override suspend fun recentCells(limit: Int): List<CellRow> = cells.recentCells(limit)

    /** The own-history tower with the global id of the cell, or null for a cell without one. */
    private suspend fun towerOf(cell: CellRow): TowerRow? {
        if (cell.cellKey.contains(LOCAL_MARKER)) return null
        val mcc = cell.mcc ?: return null
        val mnc = cell.mnc ?: return null
        val area = cell.tacLac ?: return null
        val cid = cell.cid ?: return null
        return towers.find(cell.netType, mcc, mnc, area, cid, TowerRow.SOURCE_OWN)
    }

    private companion object {
        const val LOCAL_MARKER = ":local:"
        val HISTORY_TABLES = setOf("cells", "cell_sightings", "incidents", "incident_cells", "towers")
    }
}

/**
 * Room implementation of [TimelineDao]: the network-type strip and the timeline swimlanes.
 *
 * Spans, gaps and restarts come from the radio DAOs. Incidents come from [IncidentDao].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomTimelineDao(
    private val samples: RoomSampleDao,
    private val modemHealth: ModemHealthDao,
    private val incidents: IncidentDao,
    private val queries: RadioReadModelQueries,
    private val changes: TableChanges,
) : TimelineDao {

    override suspend fun strip(simId: Long, fromMs: Long, toMs: Long): List<NetTypeSpanRow> =
        samples.spans(simId, fromMs, toMs)

    override fun observeStrip(simId: Long, fromMs: Long, toMs: Long): Flow<List<NetTypeSpanRow>> =
        samples.observeSpans(simId, fromMs, toMs)

    override suspend fun window(fromMs: Long, toMs: Long): TimelineWindow {
        val spans = queries.simIds()
            .associateWith { simId -> samples.spans(simId, fromMs, toMs) }
            .filterValues { it.isNotEmpty() }
        return TimelineWindow(
            fromMs = fromMs,
            toMs = toMs,
            spans = spans,
            incidents = incidents.incidentsBetween(fromMs, toMs),
            gaps = modemHealth.gaps(fromMs, toMs),
            restarts = modemHealth.restarts(fromMs, toMs),
        )
    }

    override fun observeWindow(fromMs: Long, toMs: Long): Flow<TimelineWindow> =
        changes.observe(WINDOW_TABLES)
            .mapLatest { window(fromMs, toMs) }
            .distinctUntilChanged()

    private companion object {
        val WINDOW_TABLES = setOf("sims", "net_type_spans", "monitoring_gaps", "modem_restarts", "incidents")
    }
}
