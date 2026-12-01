package dev.nightjar.mast.enforcement.actions.block_2g

import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskWriting
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.NetworkTypeReason
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderReasons
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderResult
import javax.inject.Inject

/**
 * The allowed network types of the "enable 2G" reason of one SIM. Android keeps 2G for emergency
 * calls when this reason blocks it, so it is the first path of block 2G.
 */
interface Enable2gReasonPort {
    /** Reads the mask of the reason for SIM slot [slot]. */
    suspend fun read(slot: Int): MaskReading

    /** Writes [mask] as the mask of the reason for SIM slot [slot]. */
    suspend fun write(slot: Int, mask: Long): MaskWriting

    companion object {
        /** True when [reading] says that the phone has no such reason (an old Android or a missing method). */
        fun isMissing(reading: MaskReading): Boolean =
            reading is MaskReading.Unavailable &&
                (
                    reading.reason == RootBinderReasons.API_MISSING ||
                        reading.reason == RootBinderReasons.API_THROWS ||
                        reading.reason == RootBinderReasons.MODEM_UNSUPPORTED
                    )
    }
}

/** The "enable 2G" reason through the root binder invoker: `get/setAllowedNetworkTypesForReason`. */
class RootBinderEnable2gPort @Inject constructor(
    private val invoker: RootBinderInvoker,
) : Enable2gReasonPort {
    override suspend fun read(slot: Int): MaskReading {
        if (slot !in 0..RootBinderRequest.MAX_SLOT) return MaskReading.Unavailable("Not a valid SIM slot.")
        val request = RootBinderRequest.GetAllowedNetworkTypes(slot, NetworkTypeReason.ENABLE_2G)
        return when (val result = invoker.call(request)) {
            is RootBinderResult.LongValue ->
                if (result.value >= 0L) MaskReading.Mask(result.value) else MaskReading.Unavailable("A negative mask.")
            is RootBinderResult.Unavailable -> MaskReading.Unavailable(result.reason)
            is RootBinderResult.BoolValue, is RootBinderResult.Specs, is RootBinderResult.Text, RootBinderResult.Done -> MaskReading.Unavailable("Unexpected result.")
        }
    }

    override suspend fun write(slot: Int, mask: Long): MaskWriting {
        if (slot !in 0..RootBinderRequest.MAX_SLOT) return MaskWriting.NotWritten("Not a valid SIM slot.")
        if (mask <= 0L || mask and NetworkTypeBits.ALL_KNOWN.inv() != 0L) {
            return MaskWriting.NotWritten("Not a valid network type mask.")
        }
        val request = RootBinderRequest.SetAllowedNetworkTypes(slot, NetworkTypeReason.ENABLE_2G, mask)
        return when (val result = invoker.call(request)) {
            is RootBinderResult.BoolValue ->
                if (result.value) MaskWriting.Done else MaskWriting.NotWritten("The phone service refused the mask.")
            is RootBinderResult.Unavailable ->
                if (result.mayHaveRun) MaskWriting.Uncertain(result.reason) else MaskWriting.NotWritten(result.reason)
            is RootBinderResult.LongValue, is RootBinderResult.Specs, is RootBinderResult.Text, RootBinderResult.Done -> MaskWriting.Uncertain("Unexpected result.")
        }
    }
}
