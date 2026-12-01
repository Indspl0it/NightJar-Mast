package dev.nightjar.mast.enforcement.actions.block_2g

import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import javax.inject.Provider

/** The result of turning VoLTE on for the voice guard. */
enum class VolteChange {
    /** VoLTE is on now, and the journal holds the old value. */
    CHANGED,

    /** The old value is not known, so nothing was changed. */
    UNREADABLE,

    /** The phone did not take the value, or the journal did not hold the change. */
    NOT_WRITTEN,

    /** A call is active, so nothing was changed. NightJar makes no change during a call. */
    CALL_ACTIVE,
}

/** The VoLTE switch of a SIM as the [VoiceGuard] uses it. Every change is in the enforcement journal. */
interface VolteSwitch {
    /** True when VoLTE is on for [slot], false when off, null when it cannot be read. */
    suspend fun read(slot: Int): Boolean?

    /** Turns VoLTE on for [slot] in one journal transaction. */
    suspend fun turnOn(slot: Int): VolteChange

    /**
     * Puts back the old value of every open change of [slot]. True when nothing is left open. It
     * never waits for a call.
     */
    suspend fun restore(slot: Int): Boolean
}

/**
 * [VolteSwitch] on the enforcement runtime: the change is a transaction of [VolteGuardAction]
 * (prior-read rule, journal, read-back), and the restore reverts the open journal chain of the SIM.
 *
 * @param restoreOpen Reverts the open chains of the SIM slot that were made by [VolteGuardAction].
 *   True when all of them are back.
 */
class JournaledVolteSwitch(
    private val action: VolteGuardAction,
    private val runtime: Provider<EnforcementRuntime>,
    private val restoreOpen: suspend (Int) -> Boolean,
) : VolteSwitch {
    override suspend fun read(slot: Int): Boolean? = when (action.observe(VolteGuardAction.targetOf(slot)).value) {
        VolteGuardAction.ON -> true
        VolteGuardAction.OFF -> false
        else -> null
    }

    override suspend fun turnOn(slot: Int): VolteChange {
        val desired = DesiredState(VolteGuardAction.targetOf(slot), VolteGuardAction.ON, TRIGGER)
        val outcome = runtime.get().execute(EnforcementRequest(action, desired, TRIGGER))
        return when (outcome) {
            is TransactionOutcome.Committed -> VolteChange.CHANGED
            is TransactionOutcome.NotStarted -> if (outcome.reason == CallContext.NO_CHANGE_DURING_CALL) {
                VolteChange.CALL_ACTIVE
            } else {
                VolteChange.UNREADABLE
            }
            else -> VolteChange.NOT_WRITTEN
        }
    }

    override suspend fun restore(slot: Int): Boolean = restoreOpen(slot)

    companion object {
        /** The trigger text of the journal records of the voice guard. */
        const val TRIGGER: String = "voice_guard"
    }
}
