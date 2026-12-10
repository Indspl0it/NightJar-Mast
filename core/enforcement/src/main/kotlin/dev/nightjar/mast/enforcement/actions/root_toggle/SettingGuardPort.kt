package dev.nightjar.mast.enforcement.actions.root_toggle

import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle

/**
 * Tells whether NightJar holds a feature of a SIM back: the reconciler stopped applying it because
 * the phone kept changing it back, until the user changes it or taps Resume. A held-back toggle
 * action holds nothing in the phone process, so the user's own change of the setting goes through.
 * The app binds it to the drift ledger of the reconciler.
 */
fun interface HeldBackQuery {
    /** True when [featureId] of [sim] is held back now. It never blocks and never throws. */
    fun heldBack(featureId: String, sim: SimSlot): Boolean
}

/**
 * An action that follows a condition of its own (for example "Wi-Fi calling off while not on a
 * trusted Wi-Fi network"). When the condition changes, the action reads a value that differs from
 * its last transaction although nothing outside NightJar changed a setting; it must change the
 * setting itself. The reconciler asks it before it counts such a difference as a reset by the phone.
 */
interface OwnConditionAction {
    /**
     * True when the current value of [target] differs from the last applied value only because the
     * condition of the action changed since that change. It never throws, except for cancellation.
     */
    suspend fun ownConditionChanged(target: Target): Boolean
}

/** One setting that a toggle action holds: the setting and its SIM slot (null when device-wide). */
data class HeldSetting(val toggle: RootToggle, val slot: Int?)

/** The result of one hold change. It never stops a toggle change. */
enum class GuardOutcome {
    /** The hook module took the holds. */
    HELD,

    /** No hook module runs, or it has no guard for these settings: the holds are kept for when it starts. */
    NO_HOOK,

    /** The holds could not be sent. */
    FAILED,
}

/**
 * The guard of the phone process: while a toggle action holds a setting, the hook drops writes from
 * other callers that move that setting away from its held value. Writes of NightJar itself always
 * pass. The app binds it to the hook policy channel; without a binding, or without an active hook
 * module, the phone can still change a setting and the reconciler sees that as drift.
 *
 * A setting that the hook has no guard for is left out by the binding.
 */
interface SettingGuardPort {
    /**
     * Makes [owner] (one action target, for example `volte_vowifi_kill@0`) hold exactly [values].
     * It replaces what [owner] held before; an empty map releases every setting of [owner]. It
     * returns when the hook module took the change, or when it cannot. It never throws.
     */
    suspend fun hold(owner: String, values: Map<HeldSetting, Boolean>): GuardOutcome
}
