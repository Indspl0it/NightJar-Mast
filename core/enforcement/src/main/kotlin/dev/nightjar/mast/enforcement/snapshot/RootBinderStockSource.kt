package dev.nightjar.mast.enforcement.snapshot

import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.NetworkTypeReason
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderResult
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle

/**
 * The stock values of the settings that the root helper changes: the allowed network types of each
 * SIM for both reasons, the on/off telephony settings, and the GNSS lock override of each SIM.
 * Each item has the name of its journal record ([StockKeys]).
 *
 * Every read goes through [RootBinderInvoker.call] as a read, so it needs no gate and records
 * nothing. A read that fails gives an unknown item with the reason key, never a guess.
 */
class RootBinderStockSource(private val invoker: RootBinderInvoker) : FrameworkStockSource {
    override suspend fun read(scope: SnapshotScope, slot: Int, only: Set<String>?): List<StockItem> {
        val items = ArrayList<StockItem>()
        when (scope) {
            SnapshotScope.GLOBAL ->
                for (toggle in RootToggle.entries.filter { !it.perSubscription }) {
                    items += toggleItem(StockKeys.toggle(toggle.code, null), only) {
                        invoker.call(RootBinderRequest.GetToggle(toggle))
                    }
                }
            SnapshotScope.SIM -> {
                if (slot < 0) return emptyList()
                for (reason in NetworkTypeReason.entries) {
                    val key = StockKeys.nettype(reason.code, slot)
                    if (wants(key, only)) {
                        items += when (val result = invoker.call(RootBinderRequest.GetAllowedNetworkTypes(slot, reason))) {
                            is RootBinderResult.LongValue -> StockItem.value(key, NetworkTypeBits.toHex(result.value))
                            else -> unknownOf(key, result)
                        }
                    }
                }
                for (toggle in RootToggle.entries.filter { it.perSubscription }) {
                    items += toggleItem(StockKeys.toggle(toggle.code, slot), only) {
                        invoker.call(RootBinderRequest.GetToggle(toggle, slot))
                    }
                }
                val lockKey = StockKeys.gpsLock(slot)
                if (wants(lockKey, only)) {
                    items += when (val result = invoker.call(RootBinderRequest.GetGpsLock(slot))) {
                        is RootBinderResult.LongValue ->
                            if (result.value == RootBinderRequest.GPS_LOCK_ABSENT) {
                                StockItem.absent(lockKey)
                            } else {
                                StockItem.value(lockKey, result.value.toString())
                            }
                        else -> unknownOf(lockKey, result)
                    }
                }
            }
        }
        return items
    }

    private suspend fun toggleItem(
        key: String,
        only: Set<String>?,
        read: suspend () -> RootBinderResult,
    ): List<StockItem> {
        if (!wants(key, only)) return emptyList()
        return listOf(
            when (val result = read()) {
                is RootBinderResult.BoolValue -> StockItem.value(key, result.value.toString())
                else -> unknownOf(key, result)
            },
        )
    }

    private fun wants(key: String, only: Set<String>?): Boolean = only == null || key in only

    private fun unknownOf(key: String, result: RootBinderResult): StockItem =
        StockItem.unknown(key, (result as? RootBinderResult.Unavailable)?.reason ?: "unexpected_result")
}
