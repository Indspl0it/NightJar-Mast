package dev.nightjar.mast.core.api.analyzer

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.plugin.Plugin
import nightjar.contract.v1.NormalizedEvent

/**
 * A detector written in Kotlin.
 *
 * An analyzer is a pure function of its inputs. It does no I/O, reads no clock and keeps no
 * mutable fields. All memory between calls is in the serialised state that the runtime passes in
 * and checkpoints. The runtime calls one analyzer from one thread per SIM, in event order.
 *
 * An analyzer must not throw. When it throws, the runtime catches the exception, keeps the old
 * state, drops the findings of that step and counts the failure. After a fixed number of failures
 * the runtime disables the analyzer and reports it on the health screen. Each step must finish
 * within the time budget in `budget_ms` of the descriptor; the runtime counts a slow step the same
 * way.
 *
 * A module contributes an analyzer through a Hilt `@IntoSet` binding of this interface.
 *
 * @since apiLevel 1
 */
public interface Analyzer : Plugin {
    /**
     * The descriptor of this analyzer: its ID, inputs, signal mapping and user text.
     *
     * @since apiLevel 1
     */
    public val descriptor: AnalyzerDescriptor

    /**
     * The serialised state for a SIM that this analyzer has not seen. The runtime also uses it
     * when a checkpoint is missing or does not parse.
     *
     * @since apiLevel 1
     */
    public fun initialState(): ByteArray

    /**
     * Handles one event for the SIM of [ctx].
     *
     * @param state The state that the previous step returned, or [initialState].
     * @param nowNs The current time, in nanoseconds of elapsed real time since boot.
     * @return The new state and the findings of this step.
     * @since apiLevel 1
     */
    public fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep

    /**
     * Handles a timer tick for the SIM of [ctx], for example to close a time window.
     *
     * @param state The state that the previous step returned, or [initialState].
     * @param nowNs The current time, in nanoseconds of elapsed real time since boot.
     * @return The new state and the findings of this step.
     * @since apiLevel 1
     */
    public fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep

    /**
     * The time, in nanoseconds of elapsed real time since boot, of the next [onTick] that has work
     * for [state]: the end of a window, a hold or a quiet period that the state records. Null when
     * the state has no time-based work, so that only an event can change it.
     *
     * This is a pure function of [state] (and [nowNs] for a clamp). It does no probing: the
     * analyzer reads its own windows. A time in the past (or at [nowNs]) means a tick is due now.
     * The runtime asks after each step and after it loads a checkpoint, and wakes the SIM lane at
     * the earliest time. There is no fixed tick.
     *
     * Rule: never return a time at which [onTick] does nothing. The runtime drops a deadline that is
     * not later than the time of the tick, and every later deadline of the same call goes with it.
     *
     * @param state The state that the previous step returned, or [initialState].
     * @param nowNs The current time, in nanoseconds of elapsed real time since boot.
     * @since apiLevel 1
     */
    public fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long?

    /**
     * The same as [nextDeadlineNs], for an analyzer whose time work depends on the lane that runs it
     * (the lower-index SIM lane does work that the other lane does not). The runtime calls this one
     * after each step and each tick, with the context of the step. The default gives the answer
     * of [nextDeadlineNs]. An analyzer that does different time work on each lane overrides it.
     * Without a context (a state that was just loaded from a checkpoint) the runtime calls
     * [nextDeadlineNs].
     *
     * @param ctx The context of the lane, as in [onTick].
     * @since apiLevel 1
     */
    public fun nextDeadlineNs(ctx: SimContext, state: ByteArray, nowNs: Long): Long? = nextDeadlineNs(state, nowNs)
}
