package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.recorder.sampler.neighbour.NeighbourReport
import dev.nightjar.mast.recorder.sampler.neighbour.NeighbourSampleWriter
import dev.nightjar.mast.recorder.sampler.neighbour.NeighbourSighting
import dev.nightjar.mast.recorder.sampler.neighbour.SibNeighbourList
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.api.NeighbourReportRow
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.SibNeighbourListRow
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * Writes the neighbour sampler's rows to the store.
 *
 * - Reports and advertised lists go to the batching writer with the neighbour class. Both tables
 *   need a `sims` row id: a row of a SIM without a `sims` row is not written and is counted in
 *   [withoutSimRow].
 * - A neighbour sighting writes one `cell_sightings` row with role `neighbour` and one neighbour
 *   sighting in the `cells` aggregate. The batching writer has no neighbour-class sighting row,
 *   so both go to the [queue], in order, together.
 */
class StoreNeighbourSampleWriter @Inject constructor(
    private val writer: BatchingWriter,
    private val queue: SequentialStoreQueue,
    private val cells: CellDao,
    private val sims: SimIdTable,
) : NeighbourSampleWriter {

    private val noSimRow = AtomicLong()
    private val dropped = AtomicLong()

    /** Rows not written because their SIM had no `sims` row. */
    val withoutSimRow: Long get() = noSimRow.get()

    /** Rows that the batching writer or the queue did not take. */
    val droppedCount: Long get() = dropped.get()

    override fun offer(report: NeighbourReport): Boolean {
        val row = toRow(report) ?: return false
        return counted(writer.offer(QueuedRow.Neighbours(row)))
    }

    override fun offer(list: SibNeighbourList): Boolean {
        val row = toRow(list) ?: return false
        return counted(writer.offer(QueuedRow.SibNeighbours(row)))
    }

    override fun offer(sighting: NeighbourSighting): Boolean {
        val simId = sims.simId(sighting.sim.index)
        return counted(
            queue.offer(sighting.tsMs) {
                cells.insertSightings(
                    listOf(
                        CellSightingRow(
                            tsMs = sighting.tsMs,
                            simId = simId,
                            cellKey = sighting.cellKey,
                            role = ROLE_NEIGHBOUR,
                            rsrp = sighting.rsrp,
                        ),
                    ),
                )
                mergeCell(cells.cell(sighting.cellKey), sighting)?.let { cells.upsertCell(it) }
            },
        )
    }

    internal fun toRow(report: NeighbourReport): NeighbourReportRow? {
        val simId = simIdOrCount(report.sim.index) ?: return null
        return NeighbourReportRow(
            tsMs = report.tsMs,
            simId = simId,
            servingCellKey = report.servingCellKey,
            neighbours = Blob.of(report.neighbours),
        )
    }

    internal fun toRow(list: SibNeighbourList): SibNeighbourListRow? {
        val simId = simIdOrCount(list.sim.index) ?: return null
        return SibNeighbourListRow(
            tsMs = list.tsMs,
            simId = simId,
            servingCellKey = list.servingCellKey,
            advertised = Blob.of(list.advertised),
        )
    }

    private fun simIdOrCount(slot: Int): Long? {
        val simId = sims.simId(slot)
        if (simId == null) noSimRow.incrementAndGet()
        return simId
    }

    private fun counted(accepted: Boolean): Boolean {
        if (!accepted) dropped.incrementAndGet()
        return accepted
    }

    internal companion object {
        const val ROLE_NEIGHBOUR: String = "neighbour"

        /**
         * The `cells` row after one neighbour sighting: one more neighbour count, the time range
         * widened, the newest RSRP, and the PCI and channel only when the aggregate has none. A new
         * cell needs a network type, from the sighting or the cell key. Without one, null: no
         * aggregate row is made.
         */
        fun mergeCell(existing: CellRow?, sighting: NeighbourSighting): CellRow? {
            if (existing == null) {
                val netType = sighting.netType ?: CellKeys.netTypeOf(sighting.cellKey) ?: return null
                return CellRow(
                    cellKey = sighting.cellKey,
                    netType = netType,
                    pci = sighting.pci,
                    arfcn = sighting.arfcn,
                    firstSeenMs = sighting.tsMs,
                    lastSeenMs = sighting.tsMs,
                    neighbourCount = 1,
                    lastRsrp = sighting.rsrp,
                )
            }
            return existing.copy(
                pci = existing.pci ?: sighting.pci,
                arfcn = existing.arfcn ?: sighting.arfcn,
                firstSeenMs = minOf(existing.firstSeenMs, sighting.tsMs),
                lastSeenMs = maxOf(existing.lastSeenMs, sighting.tsMs),
                neighbourCount = if (existing.neighbourCount == Int.MAX_VALUE) {
                    Int.MAX_VALUE
                } else {
                    existing.neighbourCount + 1
                },
                lastRsrp = sighting.rsrp ?: existing.lastRsrp,
            )
        }
    }
}
