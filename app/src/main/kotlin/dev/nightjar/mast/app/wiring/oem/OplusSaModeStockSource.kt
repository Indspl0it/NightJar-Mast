package dev.nightjar.mast.app.wiring.oem

import dev.nightjar.mast.enforcement.snapshot.FrameworkStockSource
import dev.nightjar.mast.enforcement.snapshot.SnapshotScope
import dev.nightjar.mast.enforcement.snapshot.StockItem
import dev.nightjar.mast.oem.oplus.samode.OplusSaModeAction
import dev.nightjar.mast.oem.oplus.samode.OplusSaModeConfigSource
import dev.nightjar.mast.oem.oplus.samode.OplusSaModePort

/**
 * The stock OPLUS 5G mode of a SIM slot. The OEM wiring contributes it, so the stock snapshot of
 * the app names no OEM. A phone whose profile has no such service gives nothing: the item does not
 * apply there.
 */
class OplusSaModeStockSource(
    private val config: OplusSaModeConfigSource,
    private val port: OplusSaModePort,
) : FrameworkStockSource {
    override suspend fun read(scope: SnapshotScope, slot: Int, only: Set<String>?): List<StockItem> {
        if (scope != SnapshotScope.SIM || slot < 0) return emptyList()
        if (config.config() == null) return emptyList()
        if (only != null && OplusSaModeAction.STOCK_KEY !in only) return emptyList()
        val mode = port.read(slot)
        return listOf(
            if (mode == null) {
                StockItem.unknown(OplusSaModeAction.STOCK_KEY, "read_failed")
            } else {
                StockItem.value(OplusSaModeAction.STOCK_KEY, mode.toString())
            },
        )
    }
}
