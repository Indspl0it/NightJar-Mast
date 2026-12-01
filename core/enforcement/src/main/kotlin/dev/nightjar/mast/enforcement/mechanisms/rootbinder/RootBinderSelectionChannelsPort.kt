package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionChannelsPort
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionReading
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionWriting

/**
 * [SelectionChannelsPort] over the root helper: the framework calls `getSystemSelectionChannels`
 * and `setSystemSelectionChannels` for the subscription in the slot. The invoker records the
 * revert request of each change, so the bridge can put the stock channels back after an uninstall.
 */
class RootBinderSelectionChannelsPort(
    private val invoker: RootBinderInvoker,
) : SelectionChannelsPort {
    override suspend fun read(slot: Int): SelectionReading {
        if (slot !in 0..RootBinderRequest.MAX_SLOT) return SelectionReading.Unavailable(RootBinderReasons.INVALID_REQUEST)
        return when (val result = invoker.call(RootBinderRequest.GetSelectionChannels(slot))) {
            is RootBinderResult.Specs -> SelectionReading.Specs(result.specs)
            is RootBinderResult.Unavailable -> SelectionReading.Unavailable(result.reason)
            is RootBinderResult.LongValue, is RootBinderResult.BoolValue, is RootBinderResult.Text, RootBinderResult.Done ->
                SelectionReading.Unavailable(RootBinderReasons.PROTOCOL_ERROR)
        }
    }

    override suspend fun write(slot: Int, specs: List<SelectionSpec>): SelectionWriting {
        if (slot !in 0..RootBinderRequest.MAX_SLOT) return SelectionWriting.NotWritten(RootBinderReasons.INVALID_REQUEST)
        val request = try {
            RootBinderRequest.SetSelectionChannels(slot, specs)
        } catch (e: IllegalArgumentException) {
            return SelectionWriting.NotWritten(RootBinderReasons.INVALID_REQUEST)
        }
        return when (val result = invoker.call(request)) {
            is RootBinderResult.BoolValue ->
                if (result.value) SelectionWriting.Done else SelectionWriting.NotWritten("refused_by_phone_service")
            is RootBinderResult.Unavailable ->
                if (result.mayHaveRun) {
                    SelectionWriting.Uncertain(result.reason)
                } else {
                    SelectionWriting.NotWritten(result.reason)
                }
            is RootBinderResult.LongValue, is RootBinderResult.Specs, is RootBinderResult.Text, RootBinderResult.Done ->
                SelectionWriting.Uncertain(RootBinderReasons.PROTOCOL_ERROR)
        }
    }
}
