package dev.nightjar.mast.recorder.sampler.neighbour

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.recorder.runtime.RowPriority

/**
 * One `neighbour_reports` row: the neighbours of one measurement report of one SIM.
 *
 * @property tsMs the wall-clock time of the first observation of the report.
 * @property sim the SIM slot. The app stores the id of the SIM in that slot.
 * @property servingCellKey the serving cell key of the SIM at the report, or null when not known.
 * @property neighbours the packed neighbours, see [NeighbourBlobs.packReport].
 */
class NeighbourReport(
    val tsMs: Long,
    val sim: SimSlot,
    val servingCellKey: String?,
    val neighbours: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is NeighbourReport && other.tsMs == tsMs && other.sim == sim &&
            other.servingCellKey == servingCellKey && other.neighbours.contentEquals(neighbours)

    override fun hashCode(): Int = ((tsMs.hashCode() * 31 + sim.hashCode()) * 31 + servingCellKey.hashCode()) * 31 +
        neighbours.contentHashCode()

    override fun toString(): String = "NeighbourReport(tsMs=$tsMs, sim=$sim, servingCellKey=$servingCellKey, bytes=${neighbours.size})"
}

/**
 * One `sib_neighbour_lists` row: the neighbours that a new serving cell advertises.
 *
 * @property tsMs the wall-clock time of the system information block.
 * @property sim the SIM slot.
 * @property servingCellKey the serving cell that advertises the list.
 * @property advertised the packed list, see [NeighbourBlobs.packAdvertised].
 */
class SibNeighbourList(
    val tsMs: Long,
    val sim: SimSlot,
    val servingCellKey: String,
    val advertised: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is SibNeighbourList && other.tsMs == tsMs && other.sim == sim &&
            other.servingCellKey == servingCellKey && other.advertised.contentEquals(advertised)

    override fun hashCode(): Int = ((tsMs.hashCode() * 31 + sim.hashCode()) * 31 + servingCellKey.hashCode()) * 31 +
        advertised.contentHashCode()

    override fun toString(): String = "SibNeighbourList(tsMs=$tsMs, sim=$sim, servingCellKey=$servingCellKey, bytes=${advertised.size})"
}

/**
 * One neighbour of a written report that has a cell key. The app writes one `cell_sightings` row
 * with role `neighbour`, and adds one neighbour sighting to the `cells` aggregate (neighbour count,
 * first and last seen, last RSRP, and the PCI and channel when the aggregate has none).
 *
 * @property tsMs the wall-clock time of the report.
 * @property sim the SIM slot.
 * @property cellKey the neighbour cell key.
 * @property netType the network type key of the cell, or null when not known.
 * @property pci the physical cell ID, or null.
 * @property arfcn the channel number, or null.
 * @property rsrp the RSRP in dBm, or null when absent.
 */
data class NeighbourSighting(
    val tsMs: Long,
    val sim: SimSlot,
    val cellKey: String,
    val netType: String?,
    val pci: Int?,
    val arfcn: Int?,
    val rsrp: Double?,
)

/**
 * Where the neighbour sampler writes. The app binds it to the store: every row goes to the
 * batching writer with [PRIORITY]. Each call queues one row without suspending and returns false
 * when the row was dropped. The caller counts the drops.
 */
interface NeighbourSampleWriter {
    /** Queues one `neighbour_reports` row. */
    fun offer(report: NeighbourReport): Boolean

    /** Queues one `sib_neighbour_lists` row. */
    fun offer(list: SibNeighbourList): Boolean

    /** Queues one neighbour sighting and its `cells` update. */
    fun offer(sighting: NeighbourSighting): Boolean

    companion object {
        /** The queue priority of every neighbour row. */
        val PRIORITY: RowPriority = RowPriority.NEIGHBOUR
    }
}
