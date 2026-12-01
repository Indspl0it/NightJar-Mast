package dev.nightjar.mast.policy.reconcile.schedule

import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Collects every [ReconcileTriggerSource] that the app binds (Hilt `@IntoSet`) and gives each
 * request to the scheduler.
 *
 * Each source runs in its own coroutine. A source that fails is logged and stops; the other
 * sources go on, so one broken source never stops the timer or the boot pass.
 */
class ReconcileTriggerHub @Inject constructor(
    private val sources: Set<@JvmSuppressWildcards ReconcileTriggerSource>,
) {
    /** Starts collecting in [scope] and returns the job that holds the collectors. */
    fun start(scope: CoroutineScope, scheduler: ReconcileScheduler): Job = scope.launch {
        for (source in sources.sortedBy { it.name }) {
            launch { collect(source, scheduler) }
        }
    }

    private suspend fun collect(source: ReconcileTriggerSource, scheduler: ReconcileScheduler) {
        try {
            source.triggers().collect { scheduler.request(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NjLog.w(TAG, "The reconcile trigger source ${source.name} failed and stopped.", e)
        }
    }

    private companion object {
        const val TAG: String = "ReconcileTriggerHub"
    }
}
