package dev.nightjar.mast.policy.merge

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source

/** The clocks that the repository stamps its rows and events with. The app wires the system clocks. */
interface PolicyClock {
    /** Wall-clock time in milliseconds since the Unix epoch. */
    fun wallMs(): Long

    /** Elapsed-realtime time in nanoseconds. */
    fun elapsedNs(): Long
}

/** The result of [PolicyStateRepository.commit]. */
data class CommitResult(
    /** The stored state. */
    val state: PolicyState,
    /** True when the level, the lockdown or the desired state of the SIM changed. */
    val changed: Boolean,
)

/**
 * Persists and restores the policy state of each SIM through the policy state store.
 *
 * - [load] gives the stored state, or the default for a SIM with none: level Guard, no lockdown.
 * - [commit] replaces the desired state entries of the SIM (the entries of other SIMs stay), then
 *   writes one policy state row for the SIM, and, when something changed, publishes one
 *   desired-state-changed event on the bus. The event goes out only after the store calls return,
 *   so a subscriber that reads the store sees the new state.
 * - [setLevel] changes only the level, and [commitDesired] changes only the desired entries. Each
 *   reads the stored row under the commit lock, so neither puts back an older value of the other.
 *
 * Commits run one at a time. A store failure ends the commit with its exception and publishes no
 * event. The store API holds the level, the lockdown and the desired entries only; shield
 * overrides and trigger overlays stay in memory, so a restart loses them.
 */
class PolicyStateRepository(
    private val store: PolicyStateStore,
    private val bus: EventBus,
    private val clock: PolicyClock,
) {
    private val mutex = Mutex()
    private val seq = WallSeq(WallSeq.POLICY_STATE_OFFSET)

    /** The stored state of [sim], or the default state (Guard, no lockdown) when none is stored. */
    suspend fun load(sim: SimSlot): PolicyState =
        store.get(sim) ?: PolicyState(sim, DEFAULT_LEVEL, lockdown = null, updatedMs = clock.wallMs())

    /** The states of [sims], in the given order. */
    suspend fun loadAll(sims: List<SimSlot>): List<PolicyState> = sims.map { load(it) }

    /** The stored desired state entries of [sim], sorted by feature key. */
    suspend fun desired(sim: SimSlot): List<DesiredStateEntry> =
        store.desired().filter { it.sim == sim }.sortedBy { it.featureId }

    /**
     * Writes [state] and the [desired] entries of its SIM. Every entry in [desired] must be for the
     * SIM of [state] and name a different feature.
     */
    suspend fun commit(state: PolicyState, desired: List<DesiredStateEntry>): CommitResult {
        require(desired.all { it.sim == state.sim }) { "A desired entry is for another SIM." }
        require(desired.map { it.featureId }.toSet().size == desired.size) { "Two desired entries name the same feature." }
        return mutex.withLock { commitLocked(state, desired) }
    }

    /** The body of [commit]. The caller holds the commit lock. */
    private suspend fun commitLocked(state: PolicyState, desired: List<DesiredStateEntry>): CommitResult {
        val before = store.get(state.sim)
        val allBefore = store.desired()
        val mineBefore = allBefore.filter { it.sim == state.sim }
        val mineAfter = desired.sortedBy { it.featureId }
        // The store has no transaction over both calls. The desired entries go first and the
        // row last: a crash between them leaves the old row, which is still valid, and the
        // reconciler compares the actual state with the new desired entries.
        val others = allBefore.filter { it.sim != state.sim }
        store.replaceDesired((others + mineAfter).sortedWith(compareBy({ it.sim.index }, { it.featureId })))
        store.put(state)
        val changed = before == null ||
            before.level != state.level ||
            before.lockdown != state.lockdown ||
            valuesOf(mineBefore) != valuesOf(mineAfter)
        if (changed) bus.publish(listOf(changedEvent(state, mineAfter.size)))
        return CommitResult(state, changed)
    }

    /**
     * Sets the protection level of [sim] and keeps its lockdown and its desired entries. The read
     * and the write run under the commit lock, so a concurrent [commitDesired] never puts the old
     * level back. When the level changed and [announce] is true, it publishes one
     * desired-state-changed event.
     *
     * A caller that merges the desired state of the new level right after passes [announce] false:
     * an event now would start a reconcile pass on the desired entries of the old level, which
     * changes nothing and would take the user's change as done. The commit of the merged entries
     * publishes the event instead, or the caller calls [announce] for a SIM whose entries stayed.
     */
    suspend fun setLevel(sim: SimSlot, level: Level, announce: Boolean = true): CommitResult = mutex.withLock {
        val before = store.get(sim)
        val state = (before ?: defaultState(sim)).copy(level = level, updatedMs = clock.wallMs())
        store.put(state)
        val changed = before == null || before.level != level
        if (changed && announce) bus.publish(listOf(changedEvent(state, store.desired().count { it.sim == sim })))
        CommitResult(state, changed)
    }

    /**
     * Publishes one desired-state-changed event for the stored state of [sim], so the reconciler
     * runs a pass for it. For a level change whose merge left the desired entries as they were.
     */
    suspend fun announce(sim: SimSlot) {
        val state = store.get(sim) ?: defaultState(sim)
        bus.publish(listOf(changedEvent(state, store.desired().count { it.sim == sim })))
    }

    /**
     * Writes the [desired] entries of [sim] with the stored level and lockdown of the SIM, read
     * under the commit lock. Use it when only the desired entries change: a level or a lockdown
     * that another caller writes at the same time is never overwritten with an older value.
     */
    suspend fun commitDesired(sim: SimSlot, desired: List<DesiredStateEntry>, nowMs: Long): CommitResult {
        require(desired.all { it.sim == sim }) { "A desired entry is for another SIM." }
        require(desired.map { it.featureId }.toSet().size == desired.size) {
            "Two desired entries name the same feature."
        }
        return mutex.withLock {
            val state = (store.get(sim) ?: defaultState(sim)).copy(updatedMs = nowMs)
            commitLocked(state, desired)
        }
    }

    private fun defaultState(sim: SimSlot): PolicyState =
        PolicyState(sim, DEFAULT_LEVEL, lockdown = null, updatedMs = clock.wallMs())

    /** The desired values without their computed time, which changes on every merge. */
    private fun valuesOf(entries: List<DesiredStateEntry>): Map<String, Pair<String, String>> =
        entries.associate { it.featureId to (it.value to it.source) }

    private fun changedEvent(state: PolicyState, count: Int): NormalizedEvent {
        val wallMs = clock.wallMs()
        return NormalizedEvent(
            seq = seq.next(wallMs),
            ts_elapsed_ns = clock.elapsedNs(),
            sim = state.sim.index,
            source = Source.SOURCE_APP,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = BACKEND,
            ts_wall_ms = wallMs,
            generic_event = GenericEvent(
                type = EVENT_TYPE,
                fields = mapOf(
                    "level" to state.level.key,
                    "effective_level" to state.effectiveLevel.key,
                    "lockdown_end" to (state.lockdown?.end?.key ?: ""),
                    "features" to count.toString(),
                ),
            ),
        )
    }

    companion object {
        /** The level of a SIM that has no stored state. */
        val DEFAULT_LEVEL: Level = Level.GUARD

        /** The generic event type of the desired-state-changed event. */
        const val EVENT_TYPE: String = "desired_state_changed"

        /** The backend name on the events of the policy engine. */
        const val BACKEND: String = "policy"
    }
}
