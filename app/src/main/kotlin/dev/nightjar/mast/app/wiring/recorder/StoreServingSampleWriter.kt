package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.recorder.sampler.serving.ServingCellChange
import dev.nightjar.mast.recorder.sampler.serving.ServingSampleWriter
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.TowerDao
import dev.nightjar.mast.store.api.TowerRow
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Writes the serving-cell sampler's rows to the store.
 *
 * - [offer]: one `cell_samples` row on the batching writer, with the sample class, the first that
 *   an overflow drops. The table needs a `sims` row id: a sample of a SIM without a `sims` row is
 *   not written and is counted in [withoutSimRow]. A sample with a network type that has no key is
 *   counted in [unknownNetType].
 * - [cellChanged]: the `cells` aggregate (first and last seen, serving count, last RSRP, the cell
 *   numbers), one serving `cell_sightings` row, and, for a cell with a full global identity, the
 *   own-history `towers` row (first and last seen, position from the aggregate). A write that
 *   fails throws, as the port says.
 *
 * One instance serves the whole process, so the counters show everything that the sampler offered.
 */
@Singleton
class StoreServingSampleWriter @Inject constructor(
    private val writer: BatchingWriter,
    private val cells: CellDao,
    private val towers: TowerDao,
    private val sims: SimIdTable,
    private val gaps: ModemHealthDao,
) : ServingSampleWriter {

    /** The open gap row of each SIM slot that this process opened. */
    private val openGapIds = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    private val noSimRow = AtomicLong()
    private val noNetType = AtomicLong()
    private val dropped = AtomicLong()

    /** Samples not written because their SIM had no `sims` row. */
    val withoutSimRow: Long get() = noSimRow.get()

    /** Samples not written because their network type has no key. */
    val unknownNetType: Long get() = noNetType.get()

    /** Samples that the batching writer did not take. */
    val droppedCount: Long get() = dropped.get()

    override suspend fun gapOpened(sim: SimSlot, tsMs: Long, cause: String) {
        val simId = sims.simId(sim.index) ?: return
        if (openGapIds.containsKey(sim.index)) return
        // A gap that an earlier run left open (the process stopped) is still this gap: keep it, so a
        // restart never adds a second open gap for the same SIM. Any extra open rows are closed.
        val open = gaps.openGaps().filter { it.simId == simId }.sortedBy { it.startMs }
        val keep = open.firstOrNull()
        if (keep != null) {
            openGapIds[sim.index] = keep.id
            for (extra in open.drop(1)) gaps.closeGap(extra.id, tsMs.coerceAtLeast(extra.startMs))
            NjLog.i(TAG, "A SIM gap was already open; kept it (${open.size} open rows).")
            return
        }
        openGapIds[sim.index] = gaps.insertGap(MonitoringGapRow(startMs = tsMs, cause = cause, simId = simId))
        NjLog.i(TAG, "A SIM gap opened (cause $cause).")
    }

    override suspend fun gapClosed(sim: SimSlot, tsMs: Long) {
        val simId = sims.simId(sim.index) ?: return
        val id = openGapIds.remove(sim.index)
        if (id != null) gaps.closeGap(id, tsMs)
        // Also close the open rows of this SIM that an earlier run or another cause opened, so a
        // gap of any cause (app killed, reboot, bridge down) ends when the SIM is seen again.
        var closed = if (id != null) 1 else 0
        for (row in gaps.openGaps().filter { it.simId == simId && it.id != id }) {
            gaps.closeGap(row.id, tsMs.coerceAtLeast(row.startMs))
            closed++
        }
        NjLog.i(TAG, "A SIM gap closed ($closed rows).")
    }

    override fun offer(sample: CellSample): Boolean {
        val row = toRow(sample) ?: return false
        val accepted = writer.offer(QueuedRow.Sample(row))
        if (!accepted) dropped.incrementAndGet()
        return accepted
    }

    /** The `cell_samples` row of [sample], or null when it cannot be written. */
    internal fun toRow(sample: CellSample): CellSampleRow? {
        val netType = CellKeys.netTypeKey(sample.netType)
        if (netType == null) {
            noNetType.incrementAndGet()
            return null
        }
        val simId = sims.simId(sample.sim.index)
        if (simId == null) {
            noSimRow.incrementAndGet()
            return null
        }
        return CellSampleRow(
            tsMs = sample.tsMs,
            simId = simId,
            netType = netType,
            band = sample.band,
            arfcn = sample.arfcn,
            pci = sample.pci,
            cellKey = sample.cellKey,
            tac = sample.tac,
            rsrp = sample.rsrp,
            rsrq = sample.rsrq,
            sinr = sample.sinr,
            ta = sample.ta,
            nrState = sample.nrState,
            screenOn = sample.screenOn,
        )
    }

    override suspend fun cellChanged(change: ServingCellChange) {
        val cell = mergeCell(cells.cell(change.cellKey), change)
        cells.upsertCell(cell)
        cells.insertSightings(
            listOf(
                CellSightingRow(
                    tsMs = change.tsMs,
                    simId = sims.simId(change.sim.index),
                    cellKey = change.cellKey,
                    role = ROLE_SERVING,
                    rsrp = change.rsrp,
                ),
            ),
        )
        val key = towerKey(change) ?: return
        val existing = towers.find(key.radio, key.mcc, key.mnc, key.area, key.cid, TowerRow.SOURCE_OWN)
        towers.upsertTower(mergeTower(existing, key, cell, change.tsMs))
    }

    /** The global tower identity of [change], or null when a part is missing or the radio has no tower. */
    private fun towerKey(change: ServingCellChange): TowerKey? {
        if (change.netType !in TOWER_RADIOS) return null
        val mcc = change.mcc ?: return null
        val mnc = change.mnc ?: return null
        val area = change.area ?: return null
        val cid = change.cid ?: return null
        return TowerKey(change.netType, mcc, mnc, area, cid)
    }

    internal data class TowerKey(val radio: String, val mcc: Int, val mnc: Int, val area: Long, val cid: Long)

    internal companion object {
        private const val TAG = "StoreServingSampleWriter"
        const val ROLE_SERVING: String = "serving"

        /** The network types that the towers table holds. */
        val TOWER_RADIOS: Set<String> = setOf("gsm", "umts", "lte", "nr")

        /**
         * The `cells` row after [change]: one more serving sighting, the time range widened, the
         * newest RSRP and cell numbers kept, and a number that the change does not know kept from
         * [existing].
         */
        fun mergeCell(existing: CellRow?, change: ServingCellChange): CellRow {
            if (existing == null) {
                return CellRow(
                    cellKey = change.cellKey,
                    netType = change.netType,
                    mcc = change.mcc,
                    mnc = change.mnc,
                    tacLac = change.area,
                    cid = change.cid,
                    pci = change.pci,
                    arfcn = change.arfcn,
                    band = change.band,
                    firstSeenMs = change.tsMs,
                    lastSeenMs = change.tsMs,
                    servingCount = 1,
                    lastRsrp = change.rsrp,
                )
            }
            return existing.copy(
                mcc = change.mcc ?: existing.mcc,
                mnc = change.mnc ?: existing.mnc,
                tacLac = change.area ?: existing.tacLac,
                cid = change.cid ?: existing.cid,
                pci = change.pci ?: existing.pci,
                arfcn = change.arfcn ?: existing.arfcn,
                band = change.band ?: existing.band,
                firstSeenMs = minOf(existing.firstSeenMs, change.tsMs),
                lastSeenMs = maxOf(existing.lastSeenMs, change.tsMs),
                servingCount = if (existing.servingCount == Int.MAX_VALUE) Int.MAX_VALUE else existing.servingCount + 1,
                lastRsrp = change.rsrp ?: existing.lastRsrp,
            )
        }

        /**
         * The own-history `towers` row after a sighting at [tsMs]. The position comes from the
         * aggregate of [cell] when it has one, else the earlier position stays. Every other field of
         * [existing] (its id and trust stages) stays.
         */
        fun mergeTower(existing: TowerRow?, key: TowerKey, cell: CellRow, tsMs: Long): TowerRow {
            val hasPosition = cell.approxLat != null && cell.approxLon != null
            val rangeM = cell.approxAccM?.takeIf { it.isFinite() && it >= 0.0 }?.let {
                it.coerceAtMost(Int.MAX_VALUE.toDouble()).toInt()
            }
            if (existing == null) {
                return TowerRow(
                    source = TowerRow.SOURCE_OWN,
                    radio = key.radio,
                    mcc = key.mcc,
                    mnc = key.mnc,
                    area = key.area,
                    cid = key.cid,
                    lat = if (hasPosition) cell.approxLat else null,
                    lon = if (hasPosition) cell.approxLon else null,
                    rangeM = if (hasPosition) rangeM else null,
                    firstSeenMs = tsMs,
                    lastSeenMs = tsMs,
                )
            }
            return existing.copy(
                lat = if (hasPosition) cell.approxLat else existing.lat,
                lon = if (hasPosition) cell.approxLon else existing.lon,
                rangeM = if (hasPosition) rangeM else existing.rangeM,
                firstSeenMs = existing.firstSeenMs?.let { minOf(it, tsMs) } ?: tsMs,
                lastSeenMs = existing.lastSeenMs?.let { maxOf(it, tsMs) } ?: tsMs,
            )
        }
    }
}
