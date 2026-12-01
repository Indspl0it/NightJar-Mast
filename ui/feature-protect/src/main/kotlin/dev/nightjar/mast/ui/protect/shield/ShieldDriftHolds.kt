package dev.nightjar.mast.ui.protect.shield

import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow

/**
 * One feature that the reconciler paused, because the phone changed its setting back too often.
 *
 * @property sim The SIM slot of the pause, or [SimSlot.DEVICE] for the whole phone.
 */
data class HeldFeature(val featureId: String, val sim: SimSlot)

/**
 * The paused features ("drift holds") and the user action that resumes one. The app binds it; until
 * then the shield sheet shows no pause.
 */
interface ShieldDriftHolds {
    /** The paused features now. */
    val held: Flow<Set<HeldFeature>>

    /**
     * Resumes [featureId] on every SIM and for the whole phone: forgets its pause and its change
     * history, then asks for a reconcile run.
     */
    suspend fun resume(featureId: String)
}
