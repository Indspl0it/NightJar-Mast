package dev.nightjar.mast.app.wiring.radioactions

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.cell_avoid.BarCell
import dev.nightjar.mast.enforcement.actions.cell_avoid.BarResult
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellBarPort
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionCellBarPort

/**
 * The cell bar of the cell avoidance actions: the OEM bar of one cell where the phone has it, else
 * the band selection of the framework ([SelectionCellBarPort]), which works on every chipset.
 *
 * - A bar goes to the OEM port. When the OEM port refuses because it has no capability on this
 *   phone, nothing was sent, and the band selection tries the bar.
 * - An unbar goes to the band selection when its session holds the cell, else to the OEM port.
 */
class FallbackCellBarPort(
    private val oem: CellBarPort,
    private val selection: SelectionCellBarPort,
) : CellBarPort {
    override suspend fun locate(cellKey: String): BarCell? = oem.locate(cellKey)

    override suspend fun bar(sim: SimSlot, cell: BarCell, txn: TxnId): BarResult {
        val first = oem.bar(sim, cell, txn)
        return if (first is BarResult.Refused && first.reason == OEM_UNAVAILABLE) {
            selection.bar(sim, cell, txn)
        } else {
            first
        }
    }

    override suspend fun unbar(sim: SimSlot, cell: BarCell, txn: TxnId): BarResult =
        if (selection.holds(sim, cell)) selection.unbar(sim, cell, txn) else oem.unbar(sim, cell, txn)

    companion object {
        /** The refusal of the OEM port when its capability is not available. */
        const val OEM_UNAVAILABLE: String = "capability_unavailable"
    }
}
