package dev.nightjar.mast.app.wiring.policy5

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.policy.triggers.incident.IncidentOverlays
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Keeps the desired state in step with the reactive incident overlays.
 *
 * Each change of the active overlays merges the desired state again ([refresh]), so an overlay
 * that starts or ends reaches the reconciler. A burst gives at most two merges.
 *
 * No timer runs. An overlay ends when its incident is back to normal, and an overlay that missed
 * that report is older than [IncidentOverlays.MAX_AGE_MS] at the next merge, which then leaves it
 * out ([IncidentOverlays.overlaysAt] answers for the time of the merge).
 *
 * @param overlays The reactive incident overlays.
 * @param refresh Merges and commits the desired state of every SIM.
 */
class IncidentOverlayFollower(
    private val overlays: IncidentOverlays,
    private val refresh: suspend () -> Unit,
) {
    /** Starts the follower in [scope]. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        overlays.active.drop(1).distinctUntilChanged().conflate().collect {
            try {
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "The desired state could not be merged after an overlay change.", e)
            }
        }
    }

    private companion object {
        const val TAG: String = "NjIncidentOverlays"
    }
}
