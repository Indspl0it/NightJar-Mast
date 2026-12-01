package dev.nightjar.mast.app.wiring.policy3

import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyMergeInputsSource
import dev.nightjar.mast.policy.merge.PresetSource
import dev.nightjar.mast.policy.merge.PolicyMerge
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The result of one [DesiredStateRefresher.refresh]. */
sealed interface RefreshResult {
    /** The SIMs whose desired state changed and was committed. */
    data class Done(val changed: List<SimSlot>, val failed: Map<SimSlot, String>) : RefreshResult

    /** No valid presets are loaded. */
    data object NoPresets : RefreshResult
}

/**
 * Merges the desired state of every SIM again when one of its layers changes (a shield override, a
 * trigger overlay such as a schedule window or a place, a drift hold or a capability) and commits
 * it. The commit publishes the desired-state event, and that event asks the reconciler for a run.
 *
 * - Drift holds go into the merge as safety holds, so a held feature resolves to its hold.
 * - It writes only the app's own policy store. A call never holds a change.
 * - It commits a SIM only when its entries (feature, value, source) changed.
 * - Runs are one at a time. A failure of one SIM does not stop the other SIMs.
 */
class DesiredStateRefresher(
    private val presets: PresetSource,
    private val inputs: PolicyMergeInputsSource,
    private val repository: PolicyStateRepository,
    private val holds: (SimSlot) -> Map<String, String>,
) {
    private val mutex = Mutex()

    /** Merges and commits the desired state of every SIM. See the class description. */
    suspend fun refresh(): RefreshResult = mutex.withLock {
        val set = presets.presets() ?: return@withLock RefreshResult.NoPresets
        val changed = ArrayList<SimSlot>()
        val failed = LinkedHashMap<SimSlot, String>()
        for (input in inputs.inputs().distinctBy { it.sim }) {
            try {
                val held = input.copy(safetyHolds = input.safetyHolds + holds(input.sim))
                val after = PolicyMerge.desired(set, held)
                if (sameEntries(repository.desired(input.sim), after)) continue
                // The level and the lockdown are read again under the commit lock: a level that the
                // user set during this merge is never put back to the old value.
                repository.commitDesired(input.sim, after, input.nowMs)
                changed += input.sim
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "The desired state of slot ${input.sim.index} cannot be merged.", e)
                failed[input.sim] = e.javaClass.simpleName
            }
        }
        // Slot numbers and exception class names only.
        NjLog.i(
            POLICY_TAG,
            "refresh: changed=[${changed.joinToString(",") { it.index.toString() }}] " +
                "failed=[${failed.entries.joinToString(",") { (sim, name) -> "${sim.index}:$name" }}]",
        )
        RefreshResult.Done(changed, failed)
    }

    /** Runs [refresh] for the start and for each value of [changes]. A burst gives at most two runs. */
    fun start(scope: CoroutineScope, changes: Flow<Any?>): Job = scope.launch {
        changes.conflate().collect {
            try {
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "The desired state refresh failed.", e)
            }
        }
    }

    private companion object {
        const val TAG: String = "NjDesiredRefresh"
        const val POLICY_TAG: String = "NjPolicy"

        fun sameEntries(before: List<DesiredStateEntry>, after: List<DesiredStateEntry>): Boolean =
            key(before) == key(after)

        fun key(entries: List<DesiredStateEntry>): Set<Triple<String, String, String>> =
            entries.mapTo(HashSet()) { Triple(it.featureId, it.value, it.source) }
    }
}
