package dev.nightjar.mast.enforcement.actions.block_2g

import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** Why the guard keeps 2G on for a SIM. Protect shows one plain line for each. */
enum class VoiceGuardReason {
    /** VoLTE is on now, and the phone has not yet said whether IMS voice registered. */
    WAITING_FOR_IMS,

    /** IMS voice did not register after VoLTE was turned on, or VoLTE was on and IMS is still not registered. */
    IMS_NOT_REGISTERED,

    /** The VoLTE switch cannot be read, or the old value cannot be kept. */
    VOLTE_NOT_READABLE,

    /** The phone did not take the VoLTE switch. */
    VOLTE_NOT_WRITTEN,

    /** The user's own setting keeps VoLTE off on this SIM, so the guard does not turn it on. */
    VOLTE_OFF_BY_USER,

    /** A call is active. NightJar makes no change during a call, so the guard waits for the end of the call. */
    CALL_ACTIVE,
}

/** Tells the guard that the user's own setting keeps VoLTE off on a SIM. */
fun interface VolteHeldOff {
    /** True when a setting of the user enforces VoLTE off on [slot]. It never throws, except for cancellation. */
    suspend fun heldOff(slot: Int): Boolean

    companion object {
        /** Nothing holds VoLTE off. */
        val NEVER: VolteHeldOff = VolteHeldOff { false }
    }
}

/**
 * Keeps voice calls working when 2G goes off on a SIM.
 *
 * Without 2G, a call needs IMS voice (VoLTE). Before an action blocks more 2G on a SIM, [check]
 * asks whether IMS voice is registered on that SIM:
 *
 * - Registered: the 2G change goes on.
 * - No report for the SIM: the VoLTE switch tells. VoLTE on, or a switch that cannot be read: the 2G
 *   change goes on. VoLTE off: the same way as "not registered" below.
 * - The user's own VoLTE-off setting is on for the SIM: the guard does not fight it. 2G stays on.
 * - Not registered: VoLTE is turned on through the phone's own switch ([VolteSwitch]: one journal
 *   transaction that holds the old value; an old value that cannot be read ends the check). The 2G
 *   change does not run now: it waits for the IMS registration event.
 *
 * The IMS registration events decide the rest ([onImsEvent]). A registration runs the 2G change
 * again ([onReady]). A report that IMS is not registered after VoLTE was turned on puts VoLTE back
 * and keeps 2G on. No timer and no retry: only an event moves the state.
 *
 * [restore] puts VoLTE back to the old value in the journal. A revert of the 2G block and a desired
 * value that allows 2G call it, and it never waits for a call.
 */
class VoiceGuard(
    private val volte: VolteSwitch,
    private val onReady: () -> Unit,
    private val heldOff: VolteHeldOff = VolteHeldOff.NEVER,
) {
    private val mutex = Mutex()

    /** The last IMS registration report of each SIM slot. A slot with no report is not in the map. */
    private val registered = ConcurrentHashMap<Int, Boolean>()

    /** The slots that are known to have no open change, so a restore needs no journal read for them. */
    private val clean = ConcurrentHashMap.newKeySet<Int>()

    private val reasonState = MutableStateFlow<Map<Int, VoiceGuardReason>>(emptyMap())

    /** The SIMs for which 2G stays on, and why. A SIM that is not in the map has no open reason. */
    val reasons: StateFlow<Map<Int, VoiceGuardReason>> = reasonState

    /** True while VoLTE is on for [slot] because of this guard and the registration is not decided. */
    fun isPending(slot: Int): Boolean = reasonState.value[slot] == VoiceGuardReason.WAITING_FOR_IMS

    /**
     * The check before a change that blocks more 2G on [slot]: [PreflightResult.Ready] when IMS
     * voice is registered, else a refusal that names the reason. It never throws, except for
     * cancellation.
     */
    suspend fun check(slot: Int): PreflightResult = mutex.withLock {
        try {
            checkLocked(slot)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            refuse(slot, VoiceGuardReason.VOLTE_NOT_READABLE, "voice_guard_error: ${e::class.java.simpleName}")
        }
    }

    private suspend fun checkLocked(slot: Int): PreflightResult {
        val state = registered[slot]
        if (state == true) {
            clear(slot)
            return PreflightResult.Ready
        }
        // No report yet (the app just started, or the phone has not reported IMS): the switch itself
        // tells. VoLTE on, or a switch that cannot be read, lets the change go on, as before. VoLTE
        // off takes the same way as "not registered", so 2G never goes off on a SIM with no voice.
        val first = if (state == null) volte.read(slot) else null
        if (state == null && first != false) {
            clear(slot)
            return PreflightResult.Ready
        }
        if (heldOff.heldOff(slot)) return refuse(slot, VoiceGuardReason.VOLTE_OFF_BY_USER, "volte_off_by_user")
        // VoLTE is already on because of this guard: the registration is still open.
        if (isPending(slot)) return refuse(slot, VoiceGuardReason.WAITING_FOR_IMS, "ims_pending")
        val on = first ?: volte.read(slot) ?: return refuse(slot, VoiceGuardReason.VOLTE_NOT_READABLE, "volte_unreadable")
        if (on) return refuse(slot, VoiceGuardReason.IMS_NOT_REGISTERED, "ims_not_registered")
        clean.remove(slot)
        return when (volte.turnOn(slot)) {
            VolteChange.CHANGED -> refuse(slot, VoiceGuardReason.WAITING_FOR_IMS, "ims_pending")
            VolteChange.UNREADABLE -> refuse(slot, VoiceGuardReason.VOLTE_NOT_READABLE, "volte_unreadable")
            VolteChange.NOT_WRITTEN -> refuse(slot, VoiceGuardReason.VOLTE_NOT_WRITTEN, "volte_not_written")
            VolteChange.CALL_ACTIVE -> refuse(slot, VoiceGuardReason.CALL_ACTIVE, "call_active")
        }
    }

    /**
     * An IMS registration report of [slot]: [isRegistered] true when IMS voice is registered. It
     * ends the wait of this guard, either way.
     */
    suspend fun onImsEvent(slot: Int, isRegistered: Boolean) {
        if (slot < 0) return
        mutex.withLock {
            registered[slot] = isRegistered
            val reason = reasonState.value[slot]
            when {
                isRegistered && reason != null -> {
                    clear(slot)
                    onReady()
                }
                !isRegistered && reason == VoiceGuardReason.WAITING_FOR_IMS -> {
                    // IMS did not register with VoLTE on: VoLTE goes back and 2G stays on.
                    restoreLocked(slot)
                    setReason(slot, VoiceGuardReason.IMS_NOT_REGISTERED)
                }
                else -> Unit
            }
        }
    }

    /**
     * Puts VoLTE of [slot] back to the value it had before this guard turned it on. It does nothing
     * when the guard changed nothing. It never waits for a call. When the phone does not take the
     * value, the change stays open in the journal for the next restore.
     */
    suspend fun restore(slot: Int) {
        if (slot < 0 || slot in clean) return
        mutex.withLock { restoreLocked(slot) }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun restoreLocked(slot: Int) {
        try {
            if (!volte.restore(slot)) return
            clean.add(slot)
            if (reasonState.value[slot] == VoiceGuardReason.WAITING_FOR_IMS) clear(slot)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The change stays open in the journal. The next restore tries again.
        }
    }

    private fun refuse(slot: Int, reason: VoiceGuardReason, detail: String): PreflightResult.Refused {
        setReason(slot, reason)
        return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, detail)
    }

    private fun setReason(slot: Int, reason: VoiceGuardReason) = reasonState.update { it + (slot to reason) }

    private fun clear(slot: Int) = reasonState.update { it - slot }
}
