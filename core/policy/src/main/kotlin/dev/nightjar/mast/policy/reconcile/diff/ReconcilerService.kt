package dev.nightjar.mast.policy.reconcile.diff

import dev.nightjar.mast.core.api.service.control.DriftReport
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileScheduler
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The reconciler as the rest of the app sees it. A run request goes to the coalescing scheduler,
 * which runs [DiffReconciler] once at a time per SIM with at most one queued run. Drift reports
 * come from the reconciler.
 */
class ReconcilerService(
    private val scheduler: ReconcileScheduler,
    private val reconciler: DiffReconciler,
) : ReconcilerApi {
    override fun requestRun(reason: ReconcileReason) {
        scheduler.request(reason)
    }

    override fun drift(): Flow<DriftReport> = reconciler.drifts.map { it.report }
}
