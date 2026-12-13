package dev.nightjar.mast.enforcement.actions.block_2g

import dev.nightjar.mast.enforcement.mechanisms.PhoneReadiness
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
        /**
         * The [MaskWriting.NotWritten] reason of a write that the phone service did not take: it kept
         * its mask. Android does this while it has not loaded the allowed network types of the SIM,
         * for example in the first seconds after a modem restart.
         */
        const val NOT_TAKEN: String = "not_taken"

        /**
         * True when [reading] cannot be trusted yet: the phone service did not run (its process
         * restarts), or the phone has not loaded the SIM's saved allowed network types (its mask is
         * a default). The reason exists; the phone is only not ready.
         */
        fun isNotReady(reading: MaskReading): Boolean = PhoneReadiness.isNotReady(reading)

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
            // The phone service answers false when it did not take the mask (also when it has not
            // loaded the SIM yet). The caller reads the value again before it settles the change.
            is RootBinderResult.BoolValue ->
                if (result.value) MaskWriting.Done else MaskWriting.NotWritten(Enable2gReasonPort.NOT_TAKEN)
            is RootBinderResult.Unavailable ->
                if (result.mayHaveRun) MaskWriting.Uncertain(result.reason) else MaskWriting.NotWritten(result.reason)
            is RootBinderResult.LongValue, is RootBinderResult.Specs, is RootBinderResult.Text, RootBinderResult.Done -> MaskWriting.Uncertain("Unexpected result.")
        }
    }
}
