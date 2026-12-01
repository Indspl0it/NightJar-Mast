package dev.nightjar.mast.ui.protect.home.vm

import kotlinx.coroutines.flow.Flow

/** What the radio got from the last pass for the level that the user chose. */
enum class ApplyOutcome {
    /** Every change of the pass is applied, or the radio already had the values. */
    APPLIED,

    /** At least one change did not reach the radio. The level is saved. */
    FAILED,

    /** A call is active. The change runs when the call ends. */
    WAITING_FOR_CALL,
}

/**
 * Tells the Protect screen what the last pass of a level change did. The app binds it from the
 * reconciler. Without a binding the screen shows the chosen level only and makes no claim about the
 * radio. The flow emits at each change, so the screen needs no timer.
 */
interface ProtectApplyOutcomeSource {
    /** The outcome of the pass of the last level change, or null when no pass has reported yet. */
    val outcome: Flow<ApplyOutcome?>
}
