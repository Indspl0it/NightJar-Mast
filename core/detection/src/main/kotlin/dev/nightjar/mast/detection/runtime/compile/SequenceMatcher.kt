package dev.nightjar.mast.detection.runtime.compile

import dev.nightjar.mast.detection.dsl.CompiledGuard
import dev.nightjar.mast.detection.dsl.CompiledSeverity
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.dsl.GuardEvaluator
import kotlin.time.Duration

/**
 * The state of one sequence analyzer for one SIM. It is a plain value, so the checkpoint can save
 * it and two runs over the same events give the same states.
 *
 * @property state The index of the current state in the descriptor `states`.
 * @property enteredAtNs When the analyzer entered the current state, in nanoseconds of elapsed
 *   real time since boot. A transition made by a timer enters its new state at the time the timer
 *   was due, not at the time of the tick, so the result does not depend on how often ticks come.
 * @property eventsInState The number of consumed events since the analyzer entered the current
 *   state. It stops at [Int.MAX_VALUE].
 */
data class SequenceState(val state: Int, val enteredAtNs: Long, val eventsInState: Int)

/**
 * One transition that happened.
 *
 * @property transitionIndex The index in the descriptor `transitions`.
 * @property from The state name before the transition.
 * @property to The state name after the transition.
 * @property atNs When the transition happened: the event time, or the time a timer was due.
 * @property emission The finding of the transition, or null when it has no `emit`.
 */
data class FiredTransition(
    val transitionIndex: Int,
    val from: String,
    val to: String,
    val atNs: Long,
    val emission: Emission?,
)

/**
 * The result of one call to [SequenceMatcher.onEvent] or [SequenceMatcher.onTick].
 *
 * @property state The new state.
 * @property fired The transitions that happened, in order. Due timers come before the event.
 * @property stateReset True when the state passed in was not valid for this descriptor (for
 *   example a checkpoint of another version) and the matcher started again from the first state.
 * @property timerChainLimited True when more timers were due than one call may fire
 *   ([SequenceMatcher.MAX_TIMER_CHAIN]). The next call fires the rest.
 */
data class SequenceStep(
    val state: SequenceState,
    val fired: List<FiredTransition>,
    val stateReset: Boolean = false,
    val timerChainLimited: Boolean = false,
) {
    /** The findings of this step, in order. */
    val emissions: List<Emission>
        get() = fired.mapNotNull { it.emission }
}

/**
 * The compiled form of one sequence transition.
 *
 * @property index The index in the descriptor `transitions`.
 * @property from The index of the `from` state.
 * @property to The index of the `to` state.
 * @property event The `on` event type name, or null for a transition with `after` only.
 * @property guard The compiled `if`, or null when the transition has none.
 * @property afterEvents The `after` event count, or null.
 * @property afterNs The `after` duration in nanoseconds, or null.
 * @property reason The emit reason, or null when the transition has no `emit`.
 * @property severity The compiled emit severity, or null when the transition has no `emit`.
 */
internal class CompiledTransition(
    val index: Int,
    val from: Int,
    val to: Int,
    val event: String?,
    val guard: CompiledGuard?,
    val afterEvents: Int?,
    val afterNs: Long?,
    val reason: String?,
    val severity: CompiledSeverity?,
)

/**
 * A Mealy machine over consumed events, built from a sequence descriptor.
 *
 * The transitions are indexed by state and event type, so one event only looks at the
 * transitions that can match it. The rules are:
 *
 * - An event that the analyzer does not consume changes nothing.
 * - Before an event is matched, every duration timer that is due at the event time fires.
 * - For a consumed event, the transitions of the current state with that `on` type are tried in
 *   descriptor order. A transition matches when its `after` wait is over (N events before this
 *   one in the state, or the duration since the state was entered) and its `if` is true. An
 *   unknown or stopped `if` is false. The first match fires and the others are not tried.
 * - When no `on` transition fires, or the one that fired goes back to the same state, the event
 *   counts towards the state. Then the first `after: N events` transition (without `on`) whose
 *   count is reached and whose `if` is true fires.
 * - [onTick] fires the duration transitions (`after` without `on`) that are due, in order of
 *   their due time, then descriptor order.
 * - A transition to another state resets the time and the event count of the state. A transition
 *   made by an event back to the same state keeps them, so a repeated event does not extend a
 *   timeout. A transition made by a timer back to the same state restarts the wait, so a
 *   watchdog fires one time per period.
 *
 * The matcher has no mutable state. One instance serves every SIM and thread.
 */
class SequenceMatcher internal constructor(
    /** The state names, in descriptor order. The first one is the start state. */
    val states: List<String>,
    private val transitions: List<CompiledTransition>,
    private val evaluator: GuardEvaluator,
    private val budgetMs: Int,
    consumes: Set<String>,
) {
    private val consumed: Set<String> = consumes

    // For each state: event type name to the indices (in this.transitions) of its `on` transitions.
    private val byEvent: List<Map<String, IntArray>> = states.indices.map { state ->
        transitions.withIndex()
            .filter { (_, t) -> t.from == state && t.event != null }
            .groupBy({ (_, t) -> t.event.orEmpty() }, { (i, _) -> i })
            .mapValues { (_, list) -> list.toIntArray() }
    }

    // For each state: the `after: N events` transitions without `on`, in descriptor order.
    private val countTimers: List<IntArray> = states.indices.map { state ->
        transitions.indices.filter { i ->
            val t = transitions[i]
            t.from == state && t.event == null && t.afterEvents != null
        }.toIntArray()
    }

    // For each state: the duration transitions without `on`, in descriptor order.
    private val durationTimers: List<IntArray> = states.indices.map { state ->
        transitions.indices.filter { i ->
            val t = transitions[i]
            t.from == state && t.event == null && t.afterNs != null
        }.toIntArray()
    }

    /** The number of transitions that can match [eventType] in [state]. For tests and metrics. */
    fun candidateCount(state: Int, eventType: String): Int = byEvent.getOrNull(state)?.get(eventType)?.size ?: 0

    /** The state for a SIM that the analyzer has not seen: the first state, entered at [nowNs]. */
    fun initialState(nowNs: Long): SequenceState = SequenceState(0, nowNs, 0)

    /**
     * The earliest time at which a duration timer of [state] is due, or null when the state has
     * no duration timer (or the state is not valid). The scheduler uses it to plan the next tick.
     */
    fun nextDeadlineNs(state: SequenceState): Long? {
        if (!isValid(state)) return null
        return durationTimers[state.state].minOfOrNull { i -> dueAt(state, transitions[i]) }
    }

    /**
     * Handles one event of type [eventType] at [nowNs].
     *
     * @param context What the guards and severities read. It holds the current event.
     */
    fun onEvent(state: SequenceState, eventType: String, nowNs: Long, context: GuardContext): SequenceStep {
        val (start, reset) = validOrInitial(state, nowNs)
        val fired = mutableListOf<FiredTransition>()
        val timers = fireDueTimers(start, nowNs, context, fired)
        var current = timers.first
        if (eventType !in consumed) return SequenceStep(current, fired, reset, timers.second)

        val prior = current.eventsInState
        val candidates = byEvent[current.state][eventType]
        if (candidates != null) {
            for (i in candidates) {
                val t = transitions[i]
                if (!waitIsOver(current, t, prior, nowNs)) continue
                if (!guardPasses(t, context)) continue
                fired += fire(t, nowNs, context)
                if (t.to != t.from) {
                    return SequenceStep(SequenceState(t.to, nowNs, 0), fired, reset, timers.second)
                }
                // A self transition stays in the state, so the event still counts towards the
                // count timers of the state below.
                break
            }
        }

        val counted = increment(prior)
        current = current.copy(eventsInState = counted)
        for (i in countTimers[current.state]) {
            val t = transitions[i]
            val needed = t.afterEvents ?: continue
            if (counted < needed) continue
            if (!guardPasses(t, context)) continue
            fired += fire(t, nowNs, context)
            current = SequenceState(t.to, nowNs, 0)
            break
        }
        return SequenceStep(current, fired, reset, timers.second)
    }

    /**
     * Fires the duration timers that are due at [nowNs].
     *
     * @param context What the guards of the timers read. A timer guard has no event fields.
     */
    fun onTick(state: SequenceState, nowNs: Long, context: GuardContext): SequenceStep {
        val (start, reset) = validOrInitial(state, nowNs)
        val fired = mutableListOf<FiredTransition>()
        val (current, limited) = fireDueTimers(start, nowNs, context, fired)
        return SequenceStep(current, fired, reset, limited)
    }

    private fun fireDueTimers(
        start: SequenceState,
        nowNs: Long,
        context: GuardContext,
        fired: MutableList<FiredTransition>,
    ): Pair<SequenceState, Boolean> {
        var current = start
        repeat(MAX_TIMER_CHAIN) {
            val due = durationTimers[current.state]
                .map { i -> i to dueAt(current, transitions[i]) }
                .filter { (_, at) -> at <= nowNs }
                .sortedWith(compareBy({ it.second }, { it.first }))
            val next = due.firstOrNull { (i, _) -> guardPasses(transitions[i], context) }
                ?: return current to false
            val t = transitions[next.first]
            fired += fire(t, next.second, context)
            current = SequenceState(t.to, next.second, 0)
        }
        // The chain limit is reached. Report it only when another timer is still due.
        val stillDue = durationTimers[current.state].any { i -> dueAt(current, transitions[i]) <= nowNs }
        return current to stillDue
    }

    private fun fire(t: CompiledTransition, atNs: Long, context: GuardContext): FiredTransition {
        val reason = t.reason
        val severity = t.severity
        val emission = if (reason != null && severity != null) {
            emissionOf(reason, severity, t.index, context, evaluator, budgetMs)
        } else {
            null
        }
        return FiredTransition(t.index, states[t.from], states[t.to], atNs, emission)
    }

    private fun guardPasses(t: CompiledTransition, context: GuardContext): Boolean {
        val guard = t.guard ?: return true
        return evaluator.evaluate(guard, context, budgetMs).passed
    }

    private fun waitIsOver(state: SequenceState, t: CompiledTransition, prior: Int, nowNs: Long): Boolean {
        t.afterEvents?.let { if (prior < it) return false }
        t.afterNs?.let { if (elapsed(state.enteredAtNs, nowNs) < it) return false }
        return true
    }

    private fun dueAt(state: SequenceState, t: CompiledTransition): Long =
        saturatingAdd(state.enteredAtNs, t.afterNs ?: 0L)

    private fun isValid(state: SequenceState): Boolean = state.state in states.indices && state.eventsInState >= 0

    private fun validOrInitial(state: SequenceState, nowNs: Long): Pair<SequenceState, Boolean> =
        if (isValid(state)) state to false else initialState(nowNs) to true

    companion object {
        /**
         * The most timer transitions that one call fires. It bounds the work of a tick after a
         * long gap, for example a timer back to the same state with a short period.
         */
        const val MAX_TIMER_CHAIN: Int = 64

        internal fun nanosOf(duration: Duration): Long = duration.inWholeNanoseconds

        /** The time since [fromNs], or 0 when [nowNs] is earlier (an event out of order). */
        internal fun elapsed(fromNs: Long, nowNs: Long): Long {
            if (nowNs <= fromNs) return 0L
            val diff = nowNs - fromNs
            return if (diff < 0L) Long.MAX_VALUE else diff
        }

        internal fun saturatingAdd(a: Long, b: Long): Long {
            val sum = a + b
            // Overflow happens only when both have the same sign and the sum has the other sign.
            return if (((a xor sum) and (b xor sum)) < 0L) {
                if (a < 0L) Long.MIN_VALUE else Long.MAX_VALUE
            } else {
                sum
            }
        }

        private fun increment(count: Int): Int = if (count == Int.MAX_VALUE) count else count + 1
    }
}
