package dev.nightjar.mast.detection.runtime.exec

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerKind
import dev.nightjar.mast.core.api.analyzer.descriptor.EventTypeNames
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.runtime.compile.CompiledKotlin
import kotlinx.coroutines.CancellationException
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.Source
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicLong

/** How the lane of one SIM runs one analyzer. */
enum class AnalyzerMode {
    /** In the batch, in event order with the other analyzers. */
    INLINE,

    /** Too many budget overruns: in its own bounded queue, after the inline work. */
    THROTTLED,

    /** Throttled, and its queue overflowed at least one time. Its state started again then. */
    DEGRADED,

    /** Too many failed steps. It gets no more events on this SIM. */
    DISABLED,
}

/**
 * Counters of one analyzer on one SIM. Every count is since the analyzer joined the lane.
 *
 * @property steps the steps that ran, event steps and timer steps.
 * @property findings the findings made.
 * @property overruns the batches (or throttled steps) that took more thread CPU than the budget.
 * @property failures the steps that threw. This count never decays: failures far apart in time
 *   still add up, and [SchedulerConfig.maxStepFailures] of them disable the analyzer on this SIM
 *   until it leaves and joins the lane again (for example after a reload).
 * @property throttledQueued the events that wait in the throttled queue now.
 * @property throttledDropped the events that a full throttled queue dropped, and the throttled
 *   events that a lane reset removed.
 * @property skippedNoContext the steps that a Kotlin analyzer skipped because no SIM context was
 *   known.
 * @property droppedEmissions the emissions that did not become findings.
 * @property unknownRateTests the rate tests that had no answer.
 * @property stateResets the steps that found a state that did not fit and started again.
 * @property belowConfidence the consumed events that the analyzer did not get because their
 *   confidence was below its `min_confidence` (or not known). Context events never count here.
 * @property contextResets the times a Kotlin analyzer lost its SIM context after it had run, so
 *   its state started again.
 */
data class AnalyzerRunStats(
    val id: String,
    val mode: AnalyzerMode,
    val steps: Long,
    val findings: Long,
    val overruns: Long,
    val failures: Int,
    val throttledQueued: Int,
    val throttledDropped: Long,
    val skippedNoContext: Long,
    val droppedEmissions: Long,
    val unknownRateTests: Long,
    val stateResets: Long,
    val belowConfidence: Long,
    val contextResets: Long,
)

/**
 * Counters of one SIM lane.
 *
 * @property sim the SIM index, -1 for the device-wide lane.
 * @property analyzers one entry per active analyzer, in ID order.
 * @property unknownEventTypes the events whose body type this app version does not know.
 * @property contextFailures the context reads that threw.
 * @property removedQueuedEvents the throttled events that were dropped because their analyzer
 *   stopped being active.
 * @property gateCheckFailures the findings whose gate check threw. They list their gates as
 *   unknown.
 * @property laneDropResets the times the lane forgot every analyzer state because its input
 *   queue dropped events ([SimPipeline.resetAll]).
 * @property gapResets the times the lane forgot every analyzer state because a monitoring gap
 *   event arrived.
 */
data class SimLaneStats(
    val sim: Int,
    val analyzers: List<AnalyzerRunStats>,
    val unknownEventTypes: Long,
    val contextFailures: Long,
    val removedQueuedEvents: Long,
    val gateCheckFailures: Long,
    val laneDropResets: Long,
    val gapResets: Long,
)

/**
 * The output of one call into a [SimPipeline].
 *
 * @property findings the findings, in event order, then analyzer ID order.
 * @property health the pipeline-health events to publish, in order.
 */
data class PipelineOutput(val findings: List<Finding>, val health: List<NormalizedEvent>) {
    val isEmpty: Boolean
        get() = findings.isEmpty() && health.isEmpty()

    companion object {
        val EMPTY: PipelineOutput = PipelineOutput(emptyList(), emptyList())
    }
}

/**
 * Runs the active analyzers of one SIM.
 *
 * Rules:
 * - Events are handled in the order given. For each event, every inline analyzer that consumes
 *   its type runs, in analyzer ID order. A device-wide event that is not a context event reaches
 *   the Kotlin analyzers of a SIM lane only: the declarative analyzers handle it on the device
 *   lane, so no analyzer handles it more than one time. So two runs over the same events, context snapshots and
 *   states give the same findings in the same order.
 * - Each analyzer has a thread-CPU budget per batch: the descriptor `budget_ms`, held between
 *   1 ms and [SchedulerConfig.maxBudgetMs]. A batch that takes more is an overrun.
 *   [SchedulerConfig.overrunLimit] overruns within [SchedulerConfig.overrunWindowNs] move the
 *   analyzer to its throttled lane: a bounded queue that runs after the inline work. The events of
 *   a throttled analyzer keep their order and the context snapshot of their arrival.
 * - When a throttled queue is full, the queued events and the new one are dropped and counted,
 *   the analyzer state starts again (so no machine continues over missing events), the analyzer
 *   is marked degraded and one health event is made. When the queue is empty again, the analyzer
 *   is throttled again, not degraded, and one health event with the state OK is made. Nothing
 *   ever waits, so the bus is never blocked.
 * - A step that throws keeps the old state and makes no finding. After
 *   [SchedulerConfig.maxStepFailures] failures the analyzer is disabled on this SIM and one health
 *   event is made.
 * - Timer ticks reach the analyzers that have work at the tick time. A throttled analyzer gets
 *   its tick only when its queue is empty, so a tick never passes a queued event.
 * - A context read that throws counts as "not known".
 * - A monitoring gap event means events were missed, so every analyzer state, its evidence and
 *   its throttled queue are forgotten before the gap event is handled. When the lane input queue
 *   dropped events, [resetFor] does the same for the analyzers that consume a dropped type only.
 *   No machine continues over missing events.
 *
 * Not thread-safe: one coroutine on the dispatcher of this SIM calls it.
 *
 * @param deviceEventsKotlinOnly true for a live SIM lane and for a replay: a device-wide event that
 *   is not a context event then reaches the Kotlin analyzers of this lane, and the state machines
 *   of this lane as a state-only step (they move their state and make no finding). The other
 *   declarative analyzers handled it on the device lane. A state machine of a SIM needs the
 *   attach, security and registration events that the modem log cannot tie to one SIM: without
 *   them an identity request after a normal attach would look like a request with no attach.
 *   False (the default) gives it to every analyzer, for a test that runs one analyzer on one SIM lane.
 */
class SimPipeline(
    val sim: SimSlot,
    private val config: SchedulerConfig,
    private val factory: FindingFactory,
    private val contexts: AnalyzerContextSource,
    private val clock: MonotonicClock,
    private val wallClock: WallClock,
    private val cpuClock: ThreadCpuClock,
    private val healthSeq: AtomicLong,
    private val callContext: CallContext = CallContext.NONE,
    private val deviceEventsKotlinOnly: Boolean = false,
) {
    /** [stateOnly]: the step moves the state of the analyzer, and its findings are not kept. */
    private class Queued(
        val event: NormalizedEvent,
        val typeName: String,
        val input: StepInput,
        val stateOnly: Boolean = false,
    )

    private class Slot(val runner: AnalyzerRunner, val budgetNs: Long) {
        var mode: AnalyzerMode = AnalyzerMode.INLINE
        val overrunTimes: ArrayDeque<Long> = ArrayDeque()
        val queue: ArrayDeque<Queued> = ArrayDeque()
        var batchCpuNs: Long = 0L
        var steps: Long = 0L
        var findings: Long = 0L
        var overruns: Long = 0L
        var failures: Int = 0
        var throttledDropped: Long = 0L
        var skippedNoContext: Long = 0L
        var droppedEmissions: Long = 0L
        var unknownRateTests: Long = 0L
        var stateResets: Long = 0L
        var belowConfidence: Long = 0L
        var contextResets: Long = 0L
        val minRank: Int = ActivationPlanner.rank(runner.descriptor.minConfidence)

        // A Kotlin analyzer reads a SIM context, so only a SIM lane can run it.
        val needsSimContext: Boolean = runner.compiled is CompiledKotlin

        // A reporter makes findings from device-wide fan-out events, so it gets them on one lane only.
        val reportsDeviceEvents: Boolean = (runner.compiled as? CompiledKotlin)?.analyzer is DeviceEventReporter

        // A state machine of one SIM follows a procedure over events that the log may not tie to a SIM.
        val isStateMachine: Boolean = runner.descriptor.kind == AnalyzerKind.SEQUENCE

        /**
         * True when the analyzer gets [event] of type [typeName]: a context event always, any
         * other event only at or above `min_confidence`. An unknown confidence is below every
         * minimum, so it never passes for a type that is not a context type.
         */
        fun confident(event: NormalizedEvent, typeName: String): Boolean =
            typeName in CONTEXT_EVENT_TYPES || ActivationPlanner.rank(event.confidence) >= minRank

        val isThrottled: Boolean
            get() = mode == AnalyzerMode.THROTTLED || mode == AnalyzerMode.DEGRADED
    }

    private class Out {
        val findings = ArrayList<Finding>()
        val health = ArrayList<NormalizedEvent>()

        fun build(): PipelineOutput =
            if (findings.isEmpty() && health.isEmpty()) {
                PipelineOutput.EMPTY
            } else {
                PipelineOutput(findings.toList(), health.toList())
            }
    }

    // Keyed and iterated in analyzer ID order.
    private val slots = TreeMap<String, Slot>()
    private var unknownEventTypes = 0L
    private var contextFailures = 0L
    private var removedQueuedEvents = 0L
    private var gateCheckFailures = 0L
    private var laneDropResets = 0L
    private var gapResets = 0L

    /** The IDs of the analyzers in this lane, in ID order. */
    val analyzerIds: List<String>
        get() = slots.keys.toList()

    /**
     * Makes [analyzers] the active set. A new analyzer starts with no state. An analyzer that left
     * the set loses its state and its throttled queue, which is counted. When the set has the
     * same ID more than one time, the first one counts.
     */
    fun updateActive(analyzers: List<CompiledAnalyzer>) {
        val wanted = LinkedHashMap<String, CompiledAnalyzer>()
        for (analyzer in analyzers) wanted.putIfAbsent(analyzer.id, analyzer)
        val iterator = slots.entries.iterator()
        while (iterator.hasNext()) {
            val (id, slot) = iterator.next()
            // A reload gives a new compiled instance for the same ID: start it again.
            if (wanted[id] !== slot.runner.compiled) {
                removedQueuedEvents = saturatingAdd(removedQueuedEvents, slot.queue.size.toLong())
                iterator.remove()
            }
        }
        for ((id, analyzer) in wanted) {
            if (id !in slots) {
                val runner = AnalyzerRunner.of(analyzer, sim, factory, config)
                slots[id] = Slot(runner, config.budgetNs(analyzer.descriptor.budgetMs))
            }
        }
    }

    /**
     * Handles one batch of events, then runs a bounded share of the throttled work.
     *
     * @param stateOnly the sequence numbers of the events in [batch] that are state-only copies of a
     *   device-wide fan-out event (see [DeviceEventRouting.isStateOnlyCopy]). An analyzer that is a
     *   [DeviceEventReporter] does not get such a copy: the reporting lane gives it the event.
     */
    fun onEvents(batch: List<NormalizedEvent>, stateOnly: Set<Long> = emptySet()): PipelineOutput {
        val out = Out()
        for (event in batch) {
            val typeName = EventType.of(event)?.let(EventTypeNames::nameOf)
            if (typeName == null) {
                unknownEventTypes = saturatingAdd(unknownEventTypes, 1)
                continue
            }
            if (typeName == MONITORING_GAP) {
                forgetAll()
                gapResets = saturatingAdd(gapResets, 1)
            }
            var input: StepInput? = null
            val stateCopy = event.seq in stateOnly
            // A device-wide event that is not a context event is reported one time: a declarative
            // analyzer reported it on the device lane. This SIM lane gives it to Kotlin analyzers, and to
            // the state machines as a state-only step, so their state of this SIM stays complete.
            val sharedDeviceEvent = deviceEventsKotlinOnly && !sim.isDevice &&
                event.sim == SimSlot.DEVICE.index && typeName !in CONTEXT_EVENT_TYPES
            for (slot in slots.values) {
                if (slot.mode == AnalyzerMode.DISABLED || !slot.runner.compiled.accepts(typeName)) continue
                val deviceCopy = sharedDeviceEvent && !slot.needsSimContext
                if (deviceCopy && !slot.isStateMachine) continue
                if (stateCopy && slot.reportsDeviceEvents) continue
                if (!slot.confident(event, typeName)) {
                    slot.belowConfidence = saturatingAdd(slot.belowConfidence, 1)
                    continue
                }
                val stepInput = input ?: inputFor(event).also { input = it }
                if (slot.isThrottled) {
                    enqueue(slot, Queued(event, typeName, stepInput, stateOnly = deviceCopy), out)
                } else {
                    val spent = run(slot, out, stepInput, deviceCopy) { slot.runner.onEvent(event, typeName, stepInput) }
                    slot.batchCpuNs = saturatingAdd(slot.batchCpuNs, spent)
                }
            }
        }
        settleBudgets(out)
        runThrottled(config.throttledStepsPerBatch, out)
        return out.build()
    }

    /**
     * Forgets every analyzer state, its evidence and its throttled queue (counted as dropped),
     * because the lane input queue dropped events. The modes, the budgets and the counters stay.
     * The scheduler calls it at the gap: after the events from before the drop, just before the
     * first event after it.
     */
    fun resetAll() {
        forgetAll()
        laneDropResets = saturatingAdd(laneDropResets, 1)
    }

    /**
     * Forgets the state, the evidence and the throttled queue of each analyzer that consumes one of
     * the event types [lostTypes], because the lane input queue dropped events of those types. An
     * analyzer that consumes none of them saw every event of its types, so no machine of it
     * continues over a gap, and it keeps its state and its memory of what it already reported. The
     * modes, the budgets and the counters stay. The scheduler calls it at the gap: after the events
     * from before the drop, just before the first event after it. Counted as one lane drop reset
     * also when no analyzer consumes a lost type.
     */
    fun resetFor(lostTypes: Set<String>) {
        for (slot in slots.values) {
            if (lostTypes.any { slot.runner.compiled.accepts(it) }) forget(slot)
        }
        laneDropResets = saturatingAdd(laneDropResets, 1)
    }

    private fun forgetAll() {
        for (slot in slots.values) forget(slot)
    }

    private fun forget(slot: Slot) {
        slot.throttledDropped = saturatingAdd(slot.throttledDropped, slot.queue.size.toLong())
        slot.queue.clear()
        slot.runner.reset()
    }

    /** True when a throttled queue holds events. */
    fun hasThrottledWork(): Boolean = slots.values.any { it.isThrottled && it.queue.isNotEmpty() }

    /** Runs at most [maxSteps] throttled steps, one analyzer at a time in ID order. */
    fun runThrottled(maxSteps: Int): PipelineOutput {
        val out = Out()
        runThrottled(maxSteps, out)
        return out.build()
    }

    /**
     * The earliest time when an active analyzer has work for a tick, or null when no analyzer has a
     * deadline. The lane waits until then or until the next event.
     */
    fun nextDeadlineNs(): Long? {
        var earliest: Long? = null
        for (slot in slots.values) {
            if (slot.mode == AnalyzerMode.DISABLED) continue
            val deadline = slot.runner.nextDeadlineNs() ?: continue
            if (earliest == null || deadline < earliest) earliest = deadline
        }
        return earliest
    }

    /** Gives a timer tick at [nowNs] to every analyzer that has work then. */
    fun onTick(nowNs: Long): PipelineOutput {
        val out = Out()
        var input: StepInput? = null
        for (slot in slots.values) {
            if (slot.mode == AnalyzerMode.DISABLED) continue
            if (slot.isThrottled && slot.queue.isNotEmpty()) continue
            if (!slot.runner.wantsTick(nowNs)) continue
            val stepInput = input ?: inputFor(null).also { input = it }
            slot.batchCpuNs = saturatingAdd(slot.batchCpuNs, run(slot, out, stepInput) { slot.runner.onTick(nowNs, stepInput) })
        }
        settleBudgets(out)
        return out.build()
    }

    /** The states to checkpoint, by analyzer ID. Analyzers without a saved state are left out. */
    fun exportStates(): Map<String, AnalyzerState> {
        val states = LinkedHashMap<String, AnalyzerState>()
        for ((id, slot) in slots) slot.runner.exportState()?.let { states[id] = it }
        return states
    }

    /**
     * Restores saved states. Returns, for each ID of [states], true when the state was restored.
     * An ID with no active analyzer, or a state of another kind, gives false and changes nothing.
     */
    fun importStates(states: Map<String, AnalyzerState>): Map<String, Boolean> =
        states.mapValues { (id, state) -> slots[id]?.runner?.importState(state) ?: false }

    /** The current counters. */
    fun stats(): SimLaneStats = SimLaneStats(
        sim = sim.index,
        analyzers = slots.map { (id, slot) ->
            AnalyzerRunStats(
                id = id,
                mode = slot.mode,
                steps = slot.steps,
                findings = slot.findings,
                overruns = slot.overruns,
                failures = slot.failures,
                throttledQueued = slot.queue.size,
                throttledDropped = slot.throttledDropped,
                skippedNoContext = slot.skippedNoContext,
                droppedEmissions = slot.droppedEmissions,
                unknownRateTests = slot.unknownRateTests,
                stateResets = slot.stateResets,
                belowConfidence = slot.belowConfidence,
                contextResets = slot.contextResets,
            )
        },
        unknownEventTypes = unknownEventTypes,
        contextFailures = contextFailures,
        removedQueuedEvents = removedQueuedEvents,
        gateCheckFailures = gateCheckFailures,
        laneDropResets = laneDropResets,
        gapResets = gapResets,
    )

    private fun runThrottled(maxSteps: Int, out: Out) {
        var steps = 0
        while (steps < maxSteps) {
            var progressed = false
            for (slot in slots.values) {
                if (steps >= maxSteps) break
                if (!slot.isThrottled) continue
                val next = slot.queue.removeFirstOrNull() ?: continue
                val spent = run(slot, out, next.input, next.stateOnly) {
                    slot.runner.onEvent(next.event, next.typeName, next.input)
                }
                // A throttled analyzer stays throttled. Its overruns are still counted.
                if (spent > slot.budgetNs) slot.overruns = saturatingAdd(slot.overruns, 1)
                steps++
                progressed = true
            }
            if (!progressed) break
        }
        // A fault ends when the queue is empty, also when the overflow itself emptied it.
        for (slot in slots.values) endQueueFault(slot, out)
    }

    /**
     * Ends the full-queue fault of [slot] when its queue is empty: the analyzer has caught up, so it
     * is throttled again, not degraded, and one health event with the state OK follows. A DISABLED
     * analyzer never gets here. The analyzer never goes back to the inline lane by itself.
     */
    private fun endQueueFault(slot: Slot, out: Out) {
        if (slot.mode != AnalyzerMode.DEGRADED || slot.queue.isNotEmpty()) return
        slot.mode = AnalyzerMode.THROTTLED
        out.health += healthEvent(slot.runner.descriptor.id, PipelineHealth.State.STATE_OK, DETAIL_QUEUE_DRAINED)
    }

    private fun enqueue(slot: Slot, queued: Queued, out: Out) {
        if (slot.queue.size < config.throttledQueueCapacity) {
            slot.queue.addLast(queued)
            return
        }
        // Drop the whole backlog, not only the new event: a machine must never continue over a
        // gap, so the state starts again from the next event.
        slot.throttledDropped = saturatingAdd(slot.throttledDropped, slot.queue.size.toLong() + 1)
        slot.queue.clear()
        slot.runner.reset()
        if (slot.mode != AnalyzerMode.DEGRADED) {
            slot.mode = AnalyzerMode.DEGRADED
            out.health += healthEvent(slot.runner.descriptor.id, PipelineHealth.State.STATE_DEGRADED, DETAIL_QUEUE_FULL)
        }
    }

    /**
     * Runs one step of [slot] and returns the CPU time it took. With [stateOnly] the step moves the
     * state and its findings are not kept.
     */
    private fun run(slot: Slot, out: Out, input: StepInput, stateOnly: Boolean = false, block: () -> StepResult): Long {
        val cpuBefore = cpuClock.threadCpuNanos()
        val wallBefore = clock.elapsedNanos()
        val result = block()
        val cpuAfter = cpuClock.threadCpuNanos()
        val wallAfter = clock.elapsedNanos()
        val spent = if (cpuBefore >= 0 && cpuAfter >= cpuBefore) {
            cpuAfter - cpuBefore
        } else {
            // No thread CPU clock: the elapsed time is never less than the CPU time.
            (wallAfter - wallBefore).coerceAtLeast(0L)
        }
        record(slot, result, out, input.emergencyCall, input.callActive, stateOnly)
        return spent
    }

    private fun record(
        slot: Slot,
        result: StepResult,
        out: Out,
        emergencyCall: Boolean,
        callActive: Boolean,
        stateOnly: Boolean = false,
    ) {
        if (result.skippedNoContext) {
            slot.skippedNoContext = saturatingAdd(slot.skippedNoContext, 1)
            slot.contextResets = saturatingAdd(slot.contextResets, result.contextResets.toLong())
            return
        }
        slot.steps = saturatingAdd(slot.steps, 1)
        if (result.failed) {
            slot.failures = if (slot.failures == Int.MAX_VALUE) slot.failures else slot.failures + 1
            if (slot.failures >= config.maxStepFailures && slot.mode != AnalyzerMode.DISABLED) {
                slot.mode = AnalyzerMode.DISABLED
                removedQueuedEvents = saturatingAdd(removedQueuedEvents, slot.queue.size.toLong())
                slot.queue.clear()
                out.health += healthEvent(
                    slot.runner.descriptor.id,
                    PipelineHealth.State.STATE_DISABLED,
                    DETAIL_FAILURES,
                )
            }
            return
        }
        // The step already ran, so the analyzer state is up to date. Only the findings of a rule
        // that is quiet during an emergency call are dropped, and counted as dropped emissions.
        val descriptor = slot.runner.descriptor
        val kept = if (emergencyCall || callActive) {
            result.findings.filterNot {
                (emergencyCall && descriptor.quietDuringEmergencyCallFor(it.reason)) ||
                    (callActive && descriptor.quietDuringCallFor(it.reason))
            }
        } else {
            result.findings
        }
        val quieted = result.findings.size - kept.size
        // A state-only step (a device-wide event that the device lane reported) keeps no finding.
        if (!stateOnly) {
            out.findings += kept
            slot.findings = saturatingAdd(slot.findings, kept.size.toLong())
        }
        slot.droppedEmissions = saturatingAdd(slot.droppedEmissions, result.drops.size.toLong() + quieted)
        slot.unknownRateTests = saturatingAdd(slot.unknownRateTests, result.unknownRateTests.toLong())
        slot.stateResets = saturatingAdd(slot.stateResets, result.stateResets.toLong())
        gateCheckFailures = saturatingAdd(gateCheckFailures, result.gateCheckFailures.toLong())
    }

    // Compares the CPU of this batch with the budget of each inline analyzer, then starts a new batch.
    // An analyzer that moves to the throttled lane makes one live health event with the throttle
    // detail code, so the log names it. A throttled analyzer still sees every event in order, so the
    // move is not a fault: a cold start after an install overruns the budget for a few batches. Only
    // a full throttled queue (events dropped) or repeated step failures mark the analyzer degraded.
    private fun settleBudgets(out: Out) {
        val now = clock.elapsedNanos()
        for (slot in slots.values) {
            val spent = slot.batchCpuNs
            slot.batchCpuNs = 0L
            if (spent <= slot.budgetNs || slot.mode != AnalyzerMode.INLINE) continue
            slot.overruns = saturatingAdd(slot.overruns, 1)
            slot.overrunTimes.addLast(now)
            val oldest = saturatingSub(now, config.overrunWindowNs)
            while (slot.overrunTimes.isNotEmpty() && slot.overrunTimes.first() < oldest) slot.overrunTimes.removeFirst()
            while (slot.overrunTimes.size > config.overrunLimit) slot.overrunTimes.removeFirst()
            if (slot.overrunTimes.size >= config.overrunLimit) {
                slot.mode = AnalyzerMode.THROTTLED
                slot.overrunTimes.clear()
                val id = slot.runner.descriptor.id
                out.health += healthEvent(id, PipelineHealth.State.STATE_OK, DETAIL_THROTTLED)
            }
        }
    }

    private fun inputFor(event: NormalizedEvent?): StepInput {
        // One read of the call context per step: the quiet rules and the analyzers see the same value.
        val call = callContext.state.value
        val simContext: SimContext? = if (sim.isDevice) {
            null
        } else {
            try {
                contexts.simContext(sim)?.let { if (it.callActivity == call) it else it.copy(callActivity = call) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                contextFailures = saturatingAdd(contextFailures, 1)
                null
            }
        }
        val guard: GuardContext = try {
            contexts.guardContext(event, sim, simContext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            contextFailures = saturatingAdd(contextFailures, 1)
            GuardContext.NOTHING_KNOWN
        }
        val emergencyCall = call == CallActivity.EMERGENCY_CALL
        return StepInput(simContext, guard, wallClock.nowMillis(), emergencyCall, callActive = call != CallActivity.IDLE)
    }

    private fun healthEvent(analyzerId: String, state: PipelineHealth.State, detail: String): NormalizedEvent {
        val now = clock.elapsedNanos()
        return analyzerHealthEvent(
            healthSeq.incrementAndGet(),
            now,
            wallClock.nowMillis(),
            sim.index,
            analyzerId,
            state,
            detail,
        )
    }

    companion object {
        /** The health detail code of an analyzer that moved to the throttled lane after budget overruns. */
        const val DETAIL_THROTTLED: String = "throttled_over_budget"

        /** The health detail code of a throttled queue that overflowed. */
        const val DETAIL_QUEUE_FULL: String = "throttled_queue_full"

        /** The health detail code of a throttled queue that is empty again after it overflowed. */
        const val DETAIL_QUEUE_DRAINED: String = "throttled_queue_drained"

        /** The health detail code of an analyzer disabled after failed steps. */
        const val DETAIL_FAILURES: String = "step_failures"

        private val MONITORING_GAP: String = EventTypeNames.nameOf(EventType.MONITORING_GAP)
    }
}

/** Makes one analyzer pipeline-health event. Only the app publishes it. */
internal fun analyzerHealthEvent(
    seq: Long,
    nowNs: Long,
    wallMs: Long,
    sim: Int,
    componentId: String,
    state: PipelineHealth.State,
    detail: String,
): NormalizedEvent = NormalizedEvent(
    seq = seq,
    ts_elapsed_ns = nowNs,
    sim = sim,
    source = Source.SOURCE_APP,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "app",
    ts_wall_ms = wallMs.coerceAtLeast(0L),
    pipeline_health = PipelineHealth(
        component = PipelineHealth.Component.COMPONENT_ANALYZER,
        component_id = componentId,
        state = state,
        detail_code = detail,
        since_elapsed_ns = nowNs,
    ),
)

internal fun saturatingAdd(a: Long, b: Long): Long {
    val sum = a + b
    return if (((a xor sum) and (b xor sum)) < 0L) {
        if (a < 0L) Long.MIN_VALUE else Long.MAX_VALUE
    } else {
        sum
    }
}

internal fun saturatingSub(a: Long, b: Long): Long {
    val result = a - b
    return if (((a xor b) and (a xor result)) < 0L) {
        if (a < 0L) Long.MIN_VALUE else Long.MAX_VALUE
    } else {
        result
    }
}
