package dev.nightjar.mast.app.wiring.enforcement2

import dev.nightjar.mast.core.api.service.control.EnforcementControl
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.core.api.service.control.RestorePreviewItem
import dev.nightjar.mast.core.api.service.control.RestoreProgress
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import kotlinx.coroutines.flow.Flow

/**
 * The app's enforcement control. Each part runs through the enforcement module, or reports that
 * it is not available; no part reports a success that did not happen.
 *
 * - [restoreEverything]: restore everything of the enforcement module (pause first, then every
 *   committed change newest first, each as its own journalled revert).
 * - [applyNow]: while the bridge is lost, only an action that needs the bridge cannot run (the
 *   same per-action rule as the bridge link check), so the run still starts when at least one
 *   bound action runs without the bridge. It is refused only when every bound action needs the
 *   bridge. Unsupported without a bound reconciler; otherwise the reconciler starts a run at once
 *   and the result is done with no read-back: each change of that run is journalled and reported
 *   by the run itself, and the link check refuses the actions that need the bridge.
 *
 * @param restore the restore-everything flow of the enforcement module.
 * @param frozen true while enforcement is frozen (bridge lost or not connected).
 * @param runsWithoutBridge true when at least one bound action does not declare a bridge capability.
 */
internal class AppEnforcementControl(
    private val restore: () -> Flow<RestoreProgress>,
    private val frozen: () -> Boolean,
    private val runsWithoutBridge: () -> Boolean,
    private val reconciler: ReconcilerApi?,
    private val preview: suspend () -> List<RestorePreviewItem>? = { null },
) : EnforcementControl {

    override fun restoreEverything(): Flow<RestoreProgress> = restore()

    override suspend fun restorePreview(): List<RestorePreviewItem>? = preview()

    override suspend fun applyNow(): ControlResult {
        val isFrozen = try {
            frozen()
        } catch (_: RuntimeException) {
            true
        }
        if (isFrozen && !anyRunsWithoutBridge()) {
            return ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "every action needs the bridge, and the bridge is lost")
        }
        val target = reconciler ?: return ControlResult.Unsupported
        return try {
            target.requestRun(ReconcileReason.POLICY_CHANGED)
            ControlResult.Done(readBack = null)
        } catch (e: RuntimeException) {
            ControlResult.Failed("the reconcile request failed: ${e::class.java.simpleName}")
        }
    }

    /** An action list that cannot be read counts as "none runs", so the refusal stays honest. */
    private fun anyRunsWithoutBridge(): Boolean = try {
        runsWithoutBridge()
    } catch (_: RuntimeException) {
        false
    }
}
