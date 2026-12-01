package dev.nightjar.mast.recorder.sampler.serving

import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.recorder.runtime.RowPriority

/**
 * A change of the serving cell of one SIM. The app writes it to the cell history: the `cells`
 * aggregate (serving count, first and last seen, last RSRP), one serving `cell_sightings` row,
 * and the own-history `towers` row (source "own", first and last seen, position from the
 * aggregate's approximate position).
 *
 * @property tsMs the wall-clock time of the change.
 * @property sim the SIM slot.
 * @property cellKey the new serving cell key.
 * @property netType the network type key of the cell: "gsm", "umts", "lte" or "nr".
 * @property mcc the country code, or null when the cell has none (a local cell key).
 * @property mnc the network code, or null when the cell has none.
 * @property area the LAC or TAC, or null when not known.
 * @property cid the cell identity, or null when not known.
 * @property pci the physical cell ID, or null.
 * @property arfcn the channel number, or null.
 * @property band the band name, or null.
 * @property rsrp the RSRP in dBm, or null when absent.
 */
data class ServingCellChange(
    val tsMs: Long,
    val sim: SimSlot,
    val cellKey: String,
    val netType: String,
    val mcc: Int?,
    val mnc: Int?,
    val area: Long?,
    val cid: Long?,
    val pci: Int?,
    val arfcn: Int?,
    val band: String?,
    val rsrp: Double?,
)

/**
 * Where the serving-cell sampler writes. The app binds it to the store: samples go to the
 * batching writer with the sample priority (the first class an overflow drops), and cell changes
 * go to the cell history tables.
 */
interface ServingSampleWriter {
    /**
     * Queues one `cell_samples` row with priority [SAMPLE_PRIORITY], without suspending. Returns
     * false when the row was dropped.
     */
    fun offer(sample: CellSample): Boolean

    /** Writes a serving cell change to the cell history. Throws when the write fails. */
    suspend fun cellChanged(change: ServingCellChange)

    /**
     * Marks that the serving samples of [sim] stop at [tsMs] (no service, or monitoring stops), so
     * no reader stretches the last sample over the gap. [cause] is a gap cause key.
     */
    suspend fun gapOpened(sim: SimSlot, tsMs: Long, cause: String) = Unit

    /** Marks that serving samples of [sim] run again from [tsMs]. Closes the open gap of the SIM. */
    suspend fun gapClosed(sim: SimSlot, tsMs: Long) = Unit

    companion object {
        /** The queue priority of every sample row: the first class that an overflow drops. */
        val SAMPLE_PRIORITY: RowPriority = RowPriority.SAMPLE
    }
}
