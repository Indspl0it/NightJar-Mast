package dev.nightjar.mast.enforcement.actions.supl_xtra_control

import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModeStatus

/**
 * The GNSS lock (`gps.gps_lock`) of the carrier configuration of the SIM that carries mobile data.
 * The framework sends this value to the GNSS HAL at start and at each carrier configuration change.
 * Bit [NETWORK_INITIATED] locks the location sessions that the network starts; emergency sessions
 * stay allowed in every value.
 */
interface GnssLockPort {
    /** The SIM slot that carries mobile data, or null when no SIM does. */
    suspend fun dataSlot(): Int?

    /**
     * The lock bits of the SIM in [slot], [ABSENT] when its configuration has no lock, or null when
     * the value cannot be read.
     */
    suspend fun lock(slot: Int): Int?

    /**
     * Sets the lock of the SIM in [slot] to [value] (0 to 3) through a carrier configuration
     * override. [ControlResult.Done] only after the value reads back; [ControlResult.Unsupported]
     * when this phone has no such call.
     */
    suspend fun setLock(slot: Int, value: Int): ControlResult

    companion object {
        /** The value of [lock] when the configuration has no lock. */
        const val ABSENT: Int = -1

        /** The bit that locks network-initiated location sessions. */
        const val NETWORK_INITIATED: Int = 0x2
    }
}

/**
 * The hook in the system server that withholds the SIM identity from the SET ID answer of the
 * framework (the IMSI or the phone number that SUPL sends). With the hold on, the framework answers
 * "no SET ID". That is a refusal, never an invented identity.
 */
interface SetIdHoldPort {
    /** The state of the hook. */
    suspend fun status(): HookModeStatus

    /** True when the hook policy that the hooks acknowledged holds the SET ID back, false when not, null when unknown. */
    suspend fun withheld(): Boolean?

    /** Turns the hold on or off. [ControlResult.Done] after the hooks acknowledged the policy. */
    suspend fun setWithheld(withhold: Boolean, txn: TxnId): ControlResult
}
