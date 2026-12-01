package dev.nightjar.mast.app.wiring.radioactions

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.enforcement.actions.cell_avoid.BarCell
import dev.nightjar.mast.store.api.CellDao

/**
 * The channel and the physical cell ID of a cell key, for the cell avoidance. Only LTE and NR cells
 * have them. They come from the cell key itself (a local key holds both) or from the cell history
 * of the store.
 */
object CellBarLocator {
    /** The cell with the canonical [cellKey], or null when its channel or cell ID is not known. */
    suspend fun locate(cells: CellDao, cellKey: String): BarCell? {
        val net = CellKeys.netTypeOf(cellKey)?.takeIf { it in BarCell.NET_TYPES } ?: return null
        CellKeys.toProto(cellKey)?.let { key ->
            val arfcn = key.arfcn
            val pci = key.pci
            if (arfcn != null && pci != null && arfcn >= 0 && pci >= 0) return BarCell(net, arfcn, pci)
        }
        val row = cells.cell(cellKey) ?: return null
        val arfcn = row.arfcn ?: return null
        val pci = row.pci ?: return null
        if (arfcn < 0 || pci < 0) return null
        return BarCell(net, arfcn, pci)
    }
}
