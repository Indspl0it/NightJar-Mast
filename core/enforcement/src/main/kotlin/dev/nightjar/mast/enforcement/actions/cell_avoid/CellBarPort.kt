package dev.nightjar.mast.enforcement.actions.cell_avoid

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * One LTE or NR cell that the modem can bar, by its channel and physical cell ID.
 *
 * @property netType The cell key network type: `lte` or `nr`.
 * @property arfcn The EARFCN or NR-ARFCN.
 * @property pci The physical cell ID.
 */
data class BarCell(val netType: String, val arfcn: Int, val pci: Int) {
    init {
        require(netType in NET_TYPES) { "Only LTE and NR cells can be barred: $netType" }
        require(arfcn >= 0 && pci >= 0) { "A cell has no negative channel or cell ID." }
    }

    companion object {
        /** The network types of a cell bar. */
        val NET_TYPES: Set<String> = setOf("lte", "nr")
    }
}

/** How one cell bar call ended. */
sealed interface BarResult {
    /** The modem took the call. */
    data object Done : BarResult

    /**
     * The modem took the call, but the channels from before it could not be stored, so a later
     * unbar cannot put them back. The change stays applied.
     */
    data object DoneOldNotSaved : BarResult

    /** A check stopped the call. Nothing was sent. [reason] says why. */
    data class Refused(val reason: String) : BarResult

    /** The call was not sent, or the modem answered with an error. Nothing changed. */
    data class Failed(val reason: String) : BarResult

    /** The call may have reached the modem, but no answer came back. */
    data class Uncertain(val reason: String) : BarResult
}

/**
 * The cell bar of an OEM radio extension: the modem does not camp on one cell. The app binds it
 * where the phone has such an extension. The bar has no end time of its own: it ends at the unbar
 * call, which follows the removal of the untrusted mark, or at a modem restart. A phone without it
 * avoids only 2G and 3G cells, through the network-type controller.
 */
interface CellBarPort {
    /**
     * The channel and the physical cell ID of the cell with the canonical [cellKey], from the cell
     * history, or null when they are not known or the cell is not LTE or NR.
     */
    suspend fun locate(cellKey: String): BarCell?

    /** Bars [cell] on [sim] until [unbar]. A forward change. */
    suspend fun bar(sim: SimSlot, cell: BarCell, txn: TxnId): BarResult

    /** Removes the bar of [cell] on [sim]. A revert: it never waits and is never vetoed. */
    suspend fun unbar(sim: SimSlot, cell: BarCell, txn: TxnId): BarResult
}
