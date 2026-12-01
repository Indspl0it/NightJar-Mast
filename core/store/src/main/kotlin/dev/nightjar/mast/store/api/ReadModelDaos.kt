package dev.nightjar.mast.store.api

import kotlinx.coroutines.flow.Flow

/** Everything the store knows about one cell, for the tower page. */
data class CellHistory(
    val cell: CellRow,
    /** Sightings in the requested range, ordered by time. */
    val sightings: List<CellSightingRow>,
    /** Incidents linked to the cell in any role, newest opened first. */
    val incidents: List<IncidentRow>,
    /** The own-history tower with the same global id, or null for a local cell key. */
    val tower: TowerRow?,
)

/** Read model of one cell's history. Read only. */
interface CellHistoryDao {
    /** The history of the cell with sightings in the range, or null when the cell is unknown. */
    suspend fun history(cellKey: String, fromMs: Long, toMs: Long): CellHistory?

    fun observeHistory(cellKey: String, fromMs: Long, toMs: Long): Flow<CellHistory?>

    /** The [limit] most recently seen cells, most recent first. */
    suspend fun recentCells(limit: Int): List<CellRow>
}

/** The rows of the timeline for one range. */
data class TimelineWindow(
    val fromMs: Long,
    val toMs: Long,
    /** Network-type spans that overlap the range, per sim id, ordered by start. */
    val spans: Map<Long, List<NetTypeSpanRow>>,
    /** Incidents that overlap the range, ordered by `openedMs`. */
    val incidents: List<IncidentRow>,
    /** Monitoring gaps that overlap the range, ordered by start. What NightJar could not see. */
    val gaps: List<MonitoringGapRow>,
    /** Modem restarts in the range, ordered by time. */
    val restarts: List<ModemRestartRow>,
)

/** Read model of the network-type strip and the timeline swimlanes. Read only. */
interface TimelineDao {
    /** Network-type spans of one SIM that overlap the range, ordered by start. */
    suspend fun strip(simId: Long, fromMs: Long, toMs: Long): List<NetTypeSpanRow>

    fun observeStrip(simId: Long, fromMs: Long, toMs: Long): Flow<List<NetTypeSpanRow>>

    suspend fun window(fromMs: Long, toMs: Long): TimelineWindow

    fun observeWindow(fromMs: Long, toMs: Long): Flow<TimelineWindow>
}
