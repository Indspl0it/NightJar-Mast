package dev.nightjar.mast.store.api.fake

import dev.nightjar.mast.store.api.CellHistory
import dev.nightjar.mast.store.api.CellHistoryDao
import dev.nightjar.mast.store.api.CellKey
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.TimelineDao
import dev.nightjar.mast.store.api.TimelineWindow
import dev.nightjar.mast.store.api.TowerRow
import kotlinx.coroutines.flow.Flow

/** In-memory [CellHistoryDao]. */
class FakeCellHistoryDao(private val db: FakeDatabase = FakeDatabase()) : CellHistoryDao {
    private fun Tables.historyOf(cellKey: String, fromMs: Long, toMs: Long): CellHistory? {
        val cell = cells[cellKey] ?: return null
        return CellHistory(
            cell = cell,
            sightings = sightingsOf(cellKey, fromMs, toMs),
            incidents = incidentsForCellKey(cellKey),
            tower = towerOf(cell),
        )
    }

    private fun Tables.towerOf(cell: CellRow): TowerRow? {
        if (!CellKey.isValid(cell.cellKey) || cell.cellKey.contains(":local:")) return null
        val mcc = cell.mcc ?: return null
        val mnc = cell.mnc ?: return null
        val area = cell.tacLac ?: return null
        val cid = cell.cid ?: return null
        return findTower(cell.netType, mcc, mnc, area, cid, TowerRow.SOURCE_OWN)
    }

    override suspend fun history(cellKey: String, fromMs: Long, toMs: Long): CellHistory? =
        db.read { historyOf(cellKey, fromMs, toMs) }

    override fun observeHistory(cellKey: String, fromMs: Long, toMs: Long): Flow<CellHistory?> =
        db.observe { historyOf(cellKey, fromMs, toMs) }

    override suspend fun recentCells(limit: Int): List<CellRow> = db.read {
        cells.values().sortedWith(compareByDescending<CellRow> { it.lastSeenMs }.thenBy { it.cellKey }).take(limit)
    }
}

/** In-memory [TimelineDao]. */
class FakeTimelineDao(private val db: FakeDatabase = FakeDatabase()) : TimelineDao {
    private fun Tables.windowOf(fromMs: Long, toMs: Long) = TimelineWindow(
        fromMs = fromMs,
        toMs = toMs,
        spans = spansOverlapping(null, fromMs, toMs).groupBy { it.simId },
        incidents = incidentsOverlapping(fromMs, toMs),
        gaps = gapsOverlapping(fromMs, toMs),
        restarts = restartsBetween(fromMs, toMs),
    )

    override suspend fun strip(simId: Long, fromMs: Long, toMs: Long): List<NetTypeSpanRow> =
        db.read { spansOverlapping(simId, fromMs, toMs) }

    override fun observeStrip(simId: Long, fromMs: Long, toMs: Long): Flow<List<NetTypeSpanRow>> =
        db.observe { spansOverlapping(simId, fromMs, toMs) }

    override suspend fun window(fromMs: Long, toMs: Long): TimelineWindow = db.read { windowOf(fromMs, toMs) }

    override fun observeWindow(fromMs: Long, toMs: Long): Flow<TimelineWindow> = db.observe { windowOf(fromMs, toMs) }
}
