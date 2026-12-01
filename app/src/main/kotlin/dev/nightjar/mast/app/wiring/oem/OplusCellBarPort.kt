package dev.nightjar.mast.app.wiring.oem

import dev.nightjar.mast.app.wiring.radioactions.CellBarLocator
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.cell_avoid.BarCell
import dev.nightjar.mast.enforcement.actions.cell_avoid.BarResult
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellBarPort
import dev.nightjar.mast.oem.oplus.ril.OplusCellTypes
import dev.nightjar.mast.oem.oplus.ril.OplusRilPrimitives
import dev.nightjar.mast.oem.oplus.ril.RilResult
import dev.nightjar.mast.store.api.CellDao
import nightjar.contract.v1.NetType

/**
 * The cell bar of the OPLUS radio extension (`ISubsysRadio` through the hook) for the cell
 * avoidance actions.
 *
 * - The channel and the cell ID come from the cell key itself (a local key holds both) or from the
 *   cell history of the store. Only LTE and NR cells can be barred.
 * - The bar has no duration argument: the radio HAL keeps its own bar time. The bar also ends at
 *   [unbar] (the user removes the untrusted mark) or at a modem restart.
 * - The primitives check the method allow-list, the capability of the cell bar, the journal
 *   transaction. On a phone without the extension the
 *   capability is not available, so every bar is refused and nothing is sent.
 */
class OplusCellBarPort(
    private val primitives: OplusRilPrimitives,
    private val cells: CellDao,
) : CellBarPort {

    override suspend fun locate(cellKey: String): BarCell? = CellBarLocator.locate(cells, cellKey)

    override suspend fun bar(sim: SimSlot, cell: BarCell, txn: TxnId): BarResult =
        resultOf(primitives.barCell(sim, netTypeOf(cell), cell.pci, cell.arfcn, txn))

    override suspend fun unbar(sim: SimSlot, cell: BarCell, txn: TxnId): BarResult =
        resultOf(primitives.resetBarCell(sim, netTypeOf(cell), cell.pci, cell.arfcn, txn))

    companion object {
        /** The contract network type of [cell]. The mapping is the OPLUS codec ([OplusCellTypes]). */
        fun netTypeOf(cell: BarCell): NetType = OplusCellTypes.netTypeOf(cell.netType)

        /** The bar result of one primitive call. */
        fun resultOf(result: RilResult): BarResult = when (result) {
            is RilResult.Done ->
                if (result.succeeded) BarResult.Done else BarResult.Failed("the modem answered ${result.resultCode}")
            is RilResult.Refused -> BarResult.Refused(result.reason.name.lowercase())
            is RilResult.Invalid -> BarResult.Failed(result.reason)
            is RilResult.NotSent -> BarResult.Failed(result.reason)
            is RilResult.Uncertain -> BarResult.Uncertain(result.detail)
        }
    }
}
