package dev.nightjar.mast.policy.triggers.core

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.Overlay
import dev.nightjar.mast.policy.model.OverlayEnd
import dev.nightjar.mast.policy.model.PresetEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import javax.inject.Inject

/**
 * One active trigger.
 *
 * @property triggerId The ID of the trigger plug-in.
 * @property kind The kind of the trigger.
 * @property reasonKey The string resource key that tells the user why the trigger is active.
 * @property startMs When the trigger became active, in UTC epoch milliseconds. It stays the same
 *   while the trigger stays active.
 * @property untilMs When the trigger ends, in UTC epoch milliseconds, or null when the end is not
 *   known in advance.
 * @property values The feature values that the trigger adds. Empty when the trigger only marks the
 *   condition.
 * @property dropped The feature keys of the trigger whose value the merge cannot use. Those
 *   features keep the value of the lower layers.
 * @property restored True when the overlay came from the store at start and the trigger did not
 *   report its state yet.
 */
data class ActiveTriggerOverlay(
    val triggerId: String,
    val kind: TriggerKind,
    val reasonKey: String,
    val startMs: Long,
    val untilMs: Long?,
    val values: Map<String, FeatureValue>,
    val dropped: Set<String>,
    val restored: Boolean = false,
) {
    /** True at [nowMs] when the end time is not known or not reached. */
    fun liveAt(nowMs: Long): Boolean = untilMs == null || nowMs < untilMs
}

/**
 * The trigger state that the policy reads.
 *
 * @property active Every active trigger, by trigger ID. Two overlapping triggers both stay listed,
 *   also when one of them wins every feature.
 * @property overlays The overlays for the merge: for each feature, only the trigger with the
 *   strictest value keeps it (see [TriggerRuntime.effectiveOverlays]).
 */
data class TriggerSnapshot(
    val active: List<ActiveTriggerOverlay>,
    val overlays: List<Overlay>,
) {
    companion object {
        val EMPTY: TriggerSnapshot = TriggerSnapshot(emptyList(), emptyList())
    }
}

/**
 * Runs every trigger that the app binds (Hilt `@IntoSet` of [Trigger]) and keeps the overlay of each
 * active trigger.
 *
 * - When a trigger reports an active state with an overlay, its feature values become an overlay.
 *   The merge places overlays below the user overrides and above the level preset.
 * - When two triggers set the same feature, the stricter value wins (see
 *   [OverlayValues.compareStrictness]). For two values that are the same or cannot be compared, the
 *   trigger that started later wins, then the larger trigger ID.
 * - An overlay ends when its trigger reports an inactive state, or at its end time. The runtime
 *   reads the end time when it publishes or merges, and starts no timer.
 * - Overlays with an end time are stored, so after a restart they apply again until the trigger
 *   reports its state. An overlay whose end time passed is never restored.
 *
 * A trigger whose ID is empty, longer than [Overlay.MAX_ID_LENGTH] or the same as an earlier
 * trigger's ID is ignored. A trigger whose state flow fails is logged and its overlay is removed.
 *
 * @param triggers The triggers of the app.
 * @param clock The wall clock. The overlay times are wall-clock times.
 * @param store Where the overlays are kept across restarts.
 */
class TriggerRuntime @Inject constructor(
    triggers: Set<@JvmSuppressWildcards Trigger>,
    private val clock: PolicyClock,
    private val store: OverlayStore,
) {
    private val triggers: List<Trigger> = usable(triggers)
    private val mutex = Mutex()

    // Makes stores run one at a time, each with the newest entries.
    private val saveMutex = Mutex()

    // Guarded by mutex.
    private val entries = LinkedHashMap<String, ActiveTriggerOverlay>()
    private var started = false

    private val state = MutableStateFlow(TriggerSnapshot.EMPTY)

    /** The current trigger state. It changes when a trigger starts, changes or ends. */
    val snapshot: StateFlow<TriggerSnapshot> = state.asStateFlow()

    /**
     * Restores the stored overlays and starts collecting every trigger in [scope]. A second call does
     * nothing and returns a finished job.
     */
    fun start(scope: CoroutineScope): Job = scope.launch {
        val restored = mutex.withLock {
            if (started) return@launch
            started = true
            restore()
        }
        if (restored) save()
        for (trigger in triggers) {
            launch { collect(trigger) }
        }
    }

    /** The overlays for a merge at [nowMs], from the current state. */
    fun overlaysAt(nowMs: Long): List<Overlay> = effectiveOverlays(state.value.active, nowMs)

    private suspend fun restore(): Boolean {
        val now = clock.wallMs()
        val ids = triggers.map { it.meta.id }.toSet()
        val stored = try {
            store.load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            NjLog.w(TAG, "The stored overlays cannot be read.", e)
            emptyList()
        }
        var dropped = false
        for (record in stored) {
            val overlay = record.restore(now)?.takeIf { it.triggerId in ids && it.triggerId !in entries }
            if (overlay == null) {
                dropped = true
                continue
            }
            entries[overlay.triggerId] = overlay
        }
        publish(now)
        return dropped
    }

    private suspend fun collect(trigger: Trigger) {
        val id = trigger.meta.id
        try {
            trigger.states().collect { update(trigger, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NjLog.w(TAG, "The trigger $id failed. Its overlay is removed.", e)
            change { entries.remove(id) != null }
        }
    }

    private suspend fun update(trigger: Trigger, triggerState: TriggerState) {
        change {
            val id = trigger.meta.id
            val now = clock.wallMs()
            val before = entries[id]
            val next = entryOf(trigger, triggerState, now, before)
            if (next == null) {
                entries.remove(id) != null
            } else {
                entries[id] = next
                next != before
            }
        }
    }

    /**
     * Runs [mutation] under the lock. When it reports a change, it publishes the new snapshot, stores
     * the overlays.
     * No timer runs: an end time is read at the time of use, and the schedule alarm starts the next change.
     */
    private suspend fun change(mutation: () -> Boolean) {
        val changed = mutex.withLock {
            val changed = mutation()
            if (changed) publish(clock.wallMs())
            changed
        }
        if (changed) save()
    }

    /** Removes every entry whose end time is reached. Call with the lock held. */
    private fun sweep(nowMs: Long): Boolean {
        val ended = entries.values.filter { !it.liveAt(nowMs) }.map { it.triggerId }
        ended.forEach { entries.remove(it) }
        return ended.isNotEmpty()
    }

    /** Publishes the state at [nowMs]. Call with the lock held. */
    private fun publish(nowMs: Long) {
        sweep(nowMs)
        val active = entries.values.sortedBy { it.triggerId }
        state.value = TriggerSnapshot(active, effectiveOverlays(active, nowMs))
    }

    private suspend fun save() {
        saveMutex.withLock {
            val records = mutex.withLock {
                entries.values.filter { it.untilMs != null && it.values.isNotEmpty() }.map { StoredOverlay.of(it) }
            }
            try {
                store.save(records)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                NjLog.w(TAG, "The overlays could not be stored. They stay active until the app stops.", e)
            }
        }
    }

    companion object {
        private const val TAG: String = "TriggerRuntime"

        /** The triggers with a valid, unique ID, sorted by ID. The others are logged and ignored. */
        internal fun usable(triggers: Set<Trigger>): List<Trigger> {
            val seen = HashSet<String>()
            val out = ArrayList<Trigger>()
            for (trigger in triggers.sortedBy { it.meta.id }) {
                val id = trigger.meta.id
                when {
                    id.isEmpty() || id.length > Overlay.MAX_ID_LENGTH ->
                        NjLog.w(TAG, "A trigger with an invalid ID is ignored.")
                    !seen.add(id) -> NjLog.w(TAG, "A second trigger with the ID $id is ignored.")
                    else -> out += trigger
                }
            }
            return out
        }

        /**
         * The entry for [state] of [trigger] at [nowMs], or null when the trigger is not active or its
         * end time is reached. [before] keeps the start time while the trigger stays active.
         */
        internal fun entryOf(
            trigger: Trigger,
            state: TriggerState,
            nowMs: Long,
            before: ActiveTriggerOverlay?,
        ): ActiveTriggerOverlay? {
            if (!state.active) return null
            val until = state.untilWallMs
            if (until != null && nowMs >= until) return null
            val values = LinkedHashMap<String, FeatureValue>()
            val dropped = LinkedHashSet<String>()
            for ((key, value) in state.overlayAt(nowMs)?.values.orEmpty()) {
                val mapped = OverlayValues.featureValue(value)
                if (mapped == null || !PresetEntry.FEATURE_KEY.matches(key)) dropped += key else values[key] = mapped
            }
            val start = before?.takeUnless { it.restored }?.startMs ?: nowMs
            return ActiveTriggerOverlay(
                triggerId = trigger.meta.id,
                kind = trigger.kind,
                reasonKey = state.reasonKey,
                startMs = minOf(start, until ?: start),
                untilMs = until,
                values = values,
                dropped = dropped,
                restored = false,
            )
        }

        /**
         * The overlays for the merge from the [active] entries at [nowMs]. For each feature only the
         * entry with the strictest value keeps the feature; for equal or not comparable values the
         * entry that started later wins, then the larger trigger ID. An entry that wins no feature
         * gives no overlay. Every overlay applies to every SIM.
         */
        fun effectiveOverlays(active: List<ActiveTriggerOverlay>, nowMs: Long): List<Overlay> {
            val live = active.filter { it.liveAt(nowMs) && it.values.isNotEmpty() }
                .sortedWith(compareBy<ActiveTriggerOverlay> { it.startMs }.thenBy { it.triggerId })
            val winners = HashMap<String, ActiveTriggerOverlay>()
            for (entry in live) {
                for ((key, value) in entry.values) {
                    val current = winners[key]
                    val currentValue = current?.values?.get(key)
                    val stricter = currentValue?.let { OverlayValues.compareStrictness(value, it) }
                    if (current == null || stricter == null || stricter >= 0) winners[key] = entry
                }
            }
            return live.mapNotNull { entry ->
                val kept = entry.values.filterKeys { winners[it] === entry }
                if (kept.isEmpty()) return@mapNotNull null
                Overlay(
                    id = entry.triggerId,
                    sourceTrigger = entry.triggerId,
                    sim = null,
                    startMs = entry.startMs,
                    end = entry.untilMs?.let { OverlayEnd.At(it) } ?: OverlayEnd.WhileTriggerActive,
                    values = kept,
                )
            }
        }
    }
}
