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

    /**
     * Ends the pause of [featureId] for one row of "Applied now": the pause of [sim] and the pause
     * for the whole phone, which also shows on each SIM row. A null [sim] ends every pause of the
     * feature. It forgets the change history of each ended pause. It does not ask for a reconcile
     * run: the caller asks for one run after it. Returns how many pauses ended.
     */
    suspend fun release(featureId: String, sim: SimSlot?): Int
}
