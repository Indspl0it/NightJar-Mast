package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.app.wiring.sim.SimIdLookup
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.api.DroppedInterval
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.ModemRateRollupRow
import dev.nightjar.mast.store.api.ModemRateRow
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.api.TowerDao
import dev.nightjar.mast.store.api.TowerRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf

/** A batching writer that keeps the rows it takes, or refuses them all while [accept] is false. */
internal class RecordingBatchingWriter : BatchingWriter {
    val rows = mutableListOf<QueuedRow>()
    var accept = true
    val dropFlow = MutableSharedFlow<DroppedInterval>(extraBufferCapacity = 16)

    override fun offer(row: QueuedRow): Boolean {
        if (accept) rows += row
        return accept
    }

    override suspend fun flush() = Unit

    override val queued: Int get() = rows.size

    override val drops: Flow<DroppedInterval> get() = dropFlow
}

/** The cell aggregate and sightings in memory. Only the calls of the recorder writer are real. */
internal class MemoryCellDao : CellDao {
    val cells = mutableMapOf<String, CellRow>()
    val sightings = mutableListOf<CellSightingRow>()

    override suspend fun upsertCell(row: CellRow) {
        cells[row.cellKey] = row
    }

    override suspend fun cell(cellKey: String): CellRow? = cells[cellKey]

    override fun observeCell(cellKey: String): Flow<CellRow?> = flowOf(cells[cellKey])

    override suspend fun cellsSeenSince(sinceMs: Long): List<CellRow> = cells.values.filter { it.lastSeenMs >= sinceMs }

    override suspend fun cellsByPciArfcn(pci: Int, arfcn: Int): List<CellRow> =
        cells.values.filter { it.pci == pci && it.arfcn == arfcn }

    override suspend fun cellsByArea(mcc: Int, mnc: Int, tacLac: Long): List<CellRow> =
        cells.values.filter { it.mcc == mcc && it.mnc == mnc && it.tacLac == tacLac }

    override suspend fun insertSightings(rows: List<CellSightingRow>): List<Long> {
        val first = sightings.size.toLong() + 1
        sightings += rows
        return rows.indices.map { first + it }
    }

    override suspend fun sightings(cellKey: String, fromMs: Long, toMs: Long): List<CellSightingRow> =
        sightings.filter { it.cellKey == cellKey && it.tsMs >= fromMs && it.tsMs < toMs }
}

/** Own towers in memory, keyed like the table's unique index. */
internal class MemoryTowerDao : TowerDao {
    val towers = mutableListOf<TowerRow>()

    override suspend fun upsertTower(row: TowerRow): Long {
        val index = towers.indexOfFirst { it.sameKey(row) }
        return if (index >= 0) {
            val id = towers[index].id
            towers[index] = row.copy(id = id)
            id
        } else {
            val id = towers.size.toLong() + 1
            towers += row.copy(id = id)
            id
        }
    }

    override suspend fun find(radio: String, mcc: Int, mnc: Int, area: Long, cid: Long, source: String): TowerRow? =
        towers.firstOrNull {
            it.radio == radio && it.mcc == mcc && it.mnc == mnc && it.area == area && it.cid == cid &&
                it.source == source
        }

    override suspend fun updateTrust(id: Long, trust: String?): Boolean {
        val index = towers.indexOfFirst { it.id == id }
        if (index < 0) return false
        towers[index] = towers[index].copy(trust = trust)
        return true
    }

    override suspend fun inBox(south: Double, west: Double, north: Double, east: Double): List<TowerRow> = emptyList()

    override fun observeInBox(south: Double, west: Double, north: Double, east: Double): Flow<List<TowerRow>> =
        flowOf(emptyList())

    override fun observeUserUntrusted(): Flow<List<TowerRow>> =
        flowOf(towers.filter { it.source == TowerRow.SOURCE_OWN && it.trust?.contains("\"user\":\"untrusted\"") == true })

    private fun TowerRow.sameKey(other: TowerRow): Boolean = radio == other.radio && mcc == other.mcc &&
        mnc == other.mnc && area == other.area && cid == other.cid && source == other.source
}

/** Modem health rows in memory. */
internal class MemoryModemHealthDao : ModemHealthDao {
    val rates = mutableListOf<ModemRateRow>()
    val restarts = mutableListOf<ModemRestartRow>()
    val gaps = mutableListOf<MonitoringGapRow>()
    val rateRollups = mutableListOf<ModemRateRollupRow>()

    override suspend fun upsertRates(rows: List<ModemRateRow>) {
        rates += rows
    }

    override suspend fun rates(fromMs: Long, toMs: Long, msgClass: String?): List<ModemRateRow> =
        rates.filter { it.tsMs >= fromMs && it.tsMs < toMs && (msgClass == null || it.msgClass == msgClass) }

    override suspend fun upsertRateRollups(rows: List<ModemRateRollupRow>) {
        rateRollups += rows
    }

    override suspend fun rateRollups(fromMs: Long, toMs: Long, msgClass: String?): List<ModemRateRollupRow> =
        rateRollups

    override suspend fun insertRestart(row: ModemRestartRow): Long {
        restarts += row
        return restarts.size.toLong()
    }

    override suspend fun restarts(fromMs: Long, toMs: Long): List<ModemRestartRow> = restarts

    override suspend fun insertGap(row: MonitoringGapRow): Long {
        gaps += row
        return gaps.size.toLong()
    }

    /** The end time of each closed gap, by the id that [insertGap] gave (the 1-based position). */
    val closedAt = mutableMapOf<Long, Long>()

    override suspend fun closeGap(id: Long, endMs: Long): Boolean {
        if (id !in 1..gaps.size || id in closedAt) return false
        closedAt[id] = endMs
        return true
    }

    override suspend fun openGaps(): List<MonitoringGapRow> =
        gaps.mapIndexed { index, row -> row.copy(id = index + 1L) }.filter { it.id !in closedAt }

    override suspend fun gaps(fromMs: Long, toMs: Long): List<MonitoringGapRow> = gaps
}

/** The registry lookup over [rows], with the rule of the store: the row first seen last, then the highest id. */
internal class RowSimIdLookup : SimIdLookup {
    var rows: List<SimRow> = emptyList()

    override suspend fun simIdForSlot(slot: SimSlot, atMs: Long): Long? =
        if (slot.isDevice) {
            null
        } else {
            rows.filter { it.slot == slot.index && it.firstSeenMs <= atMs }
                .maxWithOrNull(compareBy<SimRow>({ it.firstSeenMs }, { it.id }))
                ?.id
        }
}

/** Gives the lookup [rows] and rebuilds the table from them. */
internal suspend fun SimIdTable.set(lookup: RowSimIdLookup, rows: List<SimRow>) {
    lookup.rows = rows
    update(rows, TestWallClock.wallMs())
}

/** A fixed clock for the adapter tests. */
internal object TestWallClock : Clock {
    override fun elapsedNs(): Long = 0L

    override fun wallMs(): Long = 1_800_000_000_000L
}
