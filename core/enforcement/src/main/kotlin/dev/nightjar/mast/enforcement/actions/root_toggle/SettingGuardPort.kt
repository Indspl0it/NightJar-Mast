package dev.nightjar.mast.enforcement.actions.root_toggle

import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle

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
