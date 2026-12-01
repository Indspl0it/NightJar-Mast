package dev.nightjar.mast.app.wiring.radioactions

import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.GnssLockPort
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderReasons
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The GNSS lock of the data SIM through the root helper: the fixed calls that read `gps.gps_lock`
 * from the carrier configuration and set it with an override that is not persistent.
 *
 * The override reaches the carrier configuration a short time after the call. A set reads the
 * value back at once. When the value is not there yet, it waits for the system's own signal that
 * the carrier configuration of that slot changed ([configChanged]) and reads back again at each
 * signal, within one time limit of [READBACK_TIMEOUT_MS] for the whole set. It gives
 * [ControlResult.Done] only when the value reads back. No timer reads the value again.
 *
 * @param call One call of the root helper (`RootBinderInvoker.call`).
 * @param dataSlot The SIM slot that carries mobile data, or null when no SIM does.
 * @param configChanged The slot index of each carrier configuration change that the system
 *   announces. A hot flow: the set starts to listen before it sends the override.
 */
class RootGnssLockPort(
    private val call: suspend (RootBinderRequest) -> RootBinderResult,
    private val dataSlot: () -> Int?,
    private val configChanged: Flow<Int>,
) : GnssLockPort {

    override suspend fun dataSlot(): Int? = dataSlot.invoke()?.takeIf { it in 0..RootBinderRequest.MAX_SLOT }

    override suspend fun lock(slot: Int): Int? {
        if (slot !in 0..RootBinderRequest.MAX_SLOT) return null
        return when (val result = call(RootBinderRequest.GetGpsLock(slot))) {
            is RootBinderResult.LongValue -> when (result.value) {
                RootBinderRequest.GPS_LOCK_ABSENT -> GnssLockPort.ABSENT
                in 0L..RootBinderRequest.GPS_LOCK_MAX.toLong() -> result.value.toInt()
                // Bits beyond the two lock bits: not a value this port can put back.
                else -> null
            }
            else -> null
        }
    }

    override suspend fun setLock(slot: Int, value: Int): ControlResult {
        if (slot !in 0..RootBinderRequest.MAX_SLOT || value !in 0..RootBinderRequest.GPS_LOCK_MAX) {
            return ControlResult.Failed("not a valid GNSS lock request")
        }
        return coroutineScope {
            // Listen before the call, so a change that comes at once is not missed.
            val applied = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeoutOrNull(READBACK_TIMEOUT_MS) {
                    configChanged.filter { it == slot }.first { lock(slot) == value }
                } != null
            }
            when (val result = call(RootBinderRequest.SetGpsLock(slot, value))) {
                RootBinderResult.Done -> Unit
                is RootBinderResult.Unavailable -> {
                    applied.cancel()
                    return@coroutineScope when (result.reason) {
                        RootBinderReasons.API_MISSING -> ControlResult.Unsupported
                        else -> ControlResult.Failed(result.reason)
                    }
                }
                else -> {
                    applied.cancel()
                    return@coroutineScope ControlResult.Failed("unexpected answer")
                }
            }
            if (lock(slot) == value) {
                applied.cancel()
                ControlResult.Done(null)
            } else if (applied.await()) {
                ControlResult.Done(null)
            } else {
                ControlResult.Failed("readback_mismatch")
            }
        }
    }

    companion object {
        /** The time limit for the value to read back after a set: one wait for the whole set. */
        const val READBACK_TIMEOUT_MS: Long = 5_000L
    }
}
