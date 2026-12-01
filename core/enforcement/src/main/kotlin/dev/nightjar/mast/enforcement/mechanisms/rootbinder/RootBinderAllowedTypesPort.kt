package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import dev.nightjar.mast.enforcement.mechanisms.nettype.AllowedNetworkTypesPort
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskWriting
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import javax.inject.Inject

/**
 * The user-reason mask of the network-type controller through the root binder invoker. The write
 * is the binder call that `cmd phone set-allowed-network-types-for-users -s <slot> <mask>` makes
 * (`setAllowedNetworkTypesForReason` with the user reason); the read is
 * `getAllowedNetworkTypesForReason` with the user reason. The app starts no shell command for it.
 */
class RootBinderAllowedTypesPort @Inject constructor(
    private val invoker: RootBinderInvoker,
) : AllowedNetworkTypesPort {
    override suspend fun readUserMask(slot: Int): MaskReading {
        if (slot !in 0..RootBinderRequest.MAX_SLOT) return MaskReading.Unavailable("Not a valid SIM slot.")
        val request = RootBinderRequest.GetAllowedNetworkTypes(slot, NetworkTypeReason.USER)
        return when (val result = invoker.call(request)) {
            is RootBinderResult.LongValue ->
                if (result.value >= 0L) {
                    MaskReading.Mask(result.value)
                } else {
                    MaskReading.Unavailable("The phone service gave a negative mask.")
                }
            is RootBinderResult.Unavailable -> MaskReading.Unavailable(result.reason)
            is RootBinderResult.BoolValue, is RootBinderResult.Specs, is RootBinderResult.Text, RootBinderResult.Done -> MaskReading.Unavailable("Unexpected result.")
        }
    }

    override suspend fun writeUserMask(slot: Int, mask: Long): MaskWriting {
        if (slot !in 0..RootBinderRequest.MAX_SLOT) return MaskWriting.NotWritten("Not a valid SIM slot.")
        if (mask <= 0L || mask and NetworkTypeBits.ALL_KNOWN.inv() != 0L) {
            return MaskWriting.NotWritten("Not a valid network type mask.")
        }
        val request = RootBinderRequest.SetAllowedNetworkTypes(slot, NetworkTypeReason.USER, mask)
        return when (val result = invoker.call(request)) {
            is RootBinderResult.BoolValue ->
                if (result.value) MaskWriting.Done else MaskWriting.NotWritten("The phone service refused the mask.")
            is RootBinderResult.Unavailable ->
                if (result.mayHaveRun) {
                    MaskWriting.Uncertain(result.reason)
                } else {
                    MaskWriting.NotWritten(result.reason)
                }
            is RootBinderResult.LongValue, is RootBinderResult.Specs, is RootBinderResult.Text, RootBinderResult.Done -> MaskWriting.Uncertain("Unexpected result.")
        }
    }
}
