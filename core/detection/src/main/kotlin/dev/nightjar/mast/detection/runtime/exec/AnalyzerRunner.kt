package dev.nightjar.mast.detection.runtime.exec

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.After
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryAnalyzer
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.runtime.compile.CompiledKotlin
import dev.nightjar.mast.detection.runtime.compile.CompiledRate
import dev.nightjar.mast.detection.runtime.compile.CompiledSequence
import dev.nightjar.mast.detection.runtime.compile.CompiledSignature
import dev.nightjar.mast.detection.runtime.compile.Emission
import dev.nightjar.mast.detection.runtime.compile.RateDecision
import dev.nightjar.mast.detection.runtime.compile.RateWindow
import dev.nightjar.mast.detection.runtime.compile.SequenceState
import kotlinx.coroutines.CancellationException
import nightjar.contract.v1.NormalizedEvent
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The state of one analyzer on one SIM that a checkpoint can save and restore.
 *
 * A signature analyzer has no state. A rate analyzer starts its window again after a restore,
 * so it has no saved state either.
 */
sealed interface AnalyzerState {
    /** The evidence events that the next finding lists, oldest first. */
    val evidence: List<EvidenceRef>

    /** A sequence analyzer: its machine state. */
    data class Sequence(val state: SequenceState, override val evidence: List<EvidenceRef>) : AnalyzerState

    /** A Kotlin analyzer: its serialised state. Equality compares the bytes. */
    class Kotlin(val bytes: ByteArray, override val evidence: List<EvidenceRef>) : AnalyzerState {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Kotlin && bytes.contentEquals(other.bytes) && evidence == other.evidence)

        override fun hashCode(): Int = 31 * bytes.contentHashCode() + evidence.hashCode()

        override fun toString(): String = "Kotlin(bytes=${bytes.size}, evidence=$evidence)"
    }
}

/**
 * What one step reads.
 *
 * @property simContext the SIM context, or null when it is not known or the lane is device-wide.
 * @property guard the guard context of the step.
 * @property wallMs the wall-clock time for a finding that has no event time of its own.
 * @property emergencyCall true when an emergency call was active when the step input was made. For
 *   a throttled event this is the value at the arrival of the event. The lane uses it to drop the
 *   findings of a rule that is quiet during an emergency call. The analyzer never reads it.
 * @property callActive true when any call, ordinary or emergency, was active when the step input
 *   was made. The lane uses it to drop the findings of a rule that is quiet during a call.
 *   The analyzer never reads it.
 */
internal class StepInput(
    val simContext: SimContext?,
    val guard: GuardContext,
    val wallMs: Long,
    val emergencyCall: Boolean = false,
    val callActive: Boolean = false,
)

/**
 * The result of one step.
 *
 * @property findings the findings, in order.
 * @property failed true when the analyzer threw. Its state is then unchanged and its findings
 *   are dropped.
 * @property skippedNoContext true when a Kotlin analyzer skipped the step because no SIM context
 *   is known.
 * @property drops the emissions that did not become findings, by reason.
 * @property unknownRateTests rate tests that had no answer.
 * @property stateResets steps that found a saved state that does not fit and started again.
 * @property gateCheckFailures findings whose gate check threw.
 * @property contextResets 1 when a Kotlin analyzer lost its SIM context after it had run, so its
 *   state started again.
 */
internal data class StepResult(
    val findings: List<Finding> = emptyList(),
    val failed: Boolean = false,
    val skippedNoContext: Boolean = false,
    val drops: List<EmissionDrop> = emptyList(),
    val unknownRateTests: Int = 0,
    val stateResets: Int = 0,
    val gateCheckFailures: Int = 0,
    val contextResets: Int = 0,
) {
    companion object {
        val NOTHING: StepResult = StepResult()
        val FAILED: StepResult = StepResult(failed = true)
        val NO_CONTEXT: StepResult = StepResult(skippedNoContext = true)
    }
}

/**
 * Runs one analyzer on one SIM. It owns the analyzer state for that SIM.
 *
 * Not thread-safe: only the lane of its SIM calls it, in event order. A step that throws keeps
 * the old state and makes no finding. A cancellation is passed on.
 */
internal sealed class AnalyzerRunner(
    val compiled: CompiledAnalyzer,
    val sim: SimSlot,
    protected val factory: FindingFactory,
    protected val config: SchedulerConfig,
) {
    val descriptor: AnalyzerDescriptor
        get() = compiled.descriptor

    // The latest consumed events, oldest first, at most config.maxEvidence.
    protected val evidence: ArrayDeque<EvidenceRef> = ArrayDeque()

    /** Handles one consumed event whose type name is [typeName]. */
    abstract fun onEvent(event: NormalizedEvent, typeName: String, input: StepInput): StepResult

    /** Handles a timer tick at [nowNs]. */
    abstract fun onTick(nowNs: Long, input: StepInput): StepResult

    /** True when [onTick] can do work at [nowNs]: its deadline has come. */
    open fun wantsTick(nowNs: Long): Boolean = nextDeadlineNs()?.let { it <= nowNs } ?: false

    /**
     * The time, in elapsed nanoseconds, when [onTick] first has work, or null when no time can give
     * it work. The lane waits for the earliest deadline or for the next event, never for a fixed
     * tick.
     */
    abstract fun nextDeadlineNs(): Long?

    /** Forgets the state and the evidence, as for a SIM that the analyzer has not seen. */
    open fun reset() {
        evidence.clear()
    }

    /** The state to checkpoint, or null when this kind has no saved state. */
    abstract fun exportState(): AnalyzerState?

    /** Restores [state]. Returns false when it is not a state of this kind; nothing changes then. */
    abstract fun importState(state: AnalyzerState): Boolean

    protected fun remember(event: NormalizedEvent) {
        evidence.addLast(EvidenceRef.of(event))
        while (evidence.size > config.maxEvidence) evidence.removeFirst()
    }

    protected fun restoreEvidence(refs: List<EvidenceRef>) {
        evidence.clear()
        refs.takeLast(config.maxEvidence).forEach(evidence::addLast)
    }

    protected fun finding(
        emission: Emission,
        event: NormalizedEvent?,
        input: StepInput,
        atNs: Long,
        refs: List<EvidenceRef>,
        rateBased: Boolean,
    ): FindingOutcome = factory.make(
        descriptor = descriptor,
        emission = emission,
        sim = sim,
        evidence = refs,
        event = event,
        cellKey = input.simContext?.cellKey,
        context = input.guard,
        tsElapsedNs = atNs,
        tsEpochMs = if (event != null && event.ts_wall_ms > 0) event.ts_wall_ms else input.wallMs,
        rateBased = rateBased,
    )

    /** Runs [block]. An exception other than a cancellation gives [StepResult.FAILED]. */
    protected fun guarded(block: () -> StepResult): StepResult = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        StepResult.FAILED
    } catch (e: NotImplementedError) {
        StepResult.FAILED
    }

    companion object {
        fun of(
            compiled: CompiledAnalyzer,
            sim: SimSlot,
            factory: FindingFactory,
            config: SchedulerConfig,
        ): AnalyzerRunner =
            when (compiled) {
                is CompiledSequence -> SequenceRunner(compiled, sim, factory, config)
                is CompiledSignature -> SignatureRunner(compiled, sim, factory, config)
                is CompiledRate -> RateRunner(compiled, sim, factory, config)
                is CompiledKotlin -> KotlinRunner(compiled, sim, factory, config)
            }
    }
}

/** Collects findings and drop reasons of one step. */
private class Collector {
    val findings = ArrayList<Finding>()
    val drops = ArrayList<EmissionDrop>()
    var gateCheckFailures = 0
        private set

    fun add(outcome: FindingOutcome) {
        when (outcome) {
            is FindingOutcome.Made -> {
                findings += outcome.finding
                if (outcome.gateCheckFailed) gateCheckFailures++
            }
            is FindingOutcome.Dropped -> drops += outcome.why
        }
    }

    fun result(unknownRateTests: Int = 0, stateResets: Int = 0): StepResult = StepResult(
        findings = findings,
        drops = drops,
        unknownRateTests = unknownRateTests,
        stateResets = stateResets,
        gateCheckFailures = gateCheckFailures,
    )
}

/**
 * A sequence analyzer. The evidence of a finding is the consumed events since the machine last
 * was in its start state (at most the evidence limit), the current event included. A timer
 * finding lists the same events without a current one.
 */
private class SequenceRunner(
    private val sequence: CompiledSequence,
    sim: SimSlot,
    factory: FindingFactory,
    config: SchedulerConfig,
) : AnalyzerRunner(sequence, sim, factory, config) {
    private var state: SequenceState? = null

    // The time of the last tick. A deadline that is not later than this is not asked for again.
    private var tickedAtNs: Long = Long.MIN_VALUE

    override fun onEvent(event: NormalizedEvent, typeName: String, input: StepInput): StepResult = guarded {
        val nowNs = event.ts_elapsed_ns
        tickedAtNs = Long.MIN_VALUE
        val current = state ?: sequence.matcher.initialState(nowNs)
        val step = sequence.matcher.onEvent(current, typeName, nowNs, input.guard)
        val collector = Collector()
        // Due duration timers fire before the event, so their findings do not list the current
        // event. Event transitions and count timers fire because of the event, so they do.
        val before = evidence.toList()
        remember(event)
        val withEvent = evidence.toList()
        for (fired in step.fired) {
            val emission = fired.emission ?: continue
            if (isDurationTimer(fired.transitionIndex)) {
                collector.add(finding(emission, null, input, fired.atNs, before, false))
            } else {
                collector.add(finding(emission, event, input, fired.atNs, withEvent, false))
            }
        }
        state = step.state
        if (step.state.state == 0) evidence.clear()
        collector.result(stateResets = if (step.stateReset) 1 else 0)
    }

    override fun onTick(nowNs: Long, input: StepInput): StepResult = guarded {
        val current = state ?: return@guarded StepResult.NOTHING
        // A timer whose guard fails leaves the deadline at or before this time. It is not asked for
        // again until an event arrives: the event runs the due timers with its own guard input.
        tickedAtNs = nowNs
        val step = sequence.matcher.onTick(current, nowNs, input.guard)
        val collector = Collector()
        val refs = evidence.toList()
        for (fired in step.fired) {
            val emission = fired.emission ?: continue
            collector.add(finding(emission, null, input, fired.atNs, refs, false))
        }
        state = step.state
        if (step.state.state == 0) evidence.clear()
        collector.result(stateResets = if (step.stateReset) 1 else 0)
    }

    private fun isDurationTimer(index: Int): Boolean {
        val transition = descriptor.transitions.getOrNull(index) ?: return false
        return transition.event == null && transition.after is After.Elapsed
    }

    override fun nextDeadlineNs(): Long? {
        val current = state ?: return null
        return sequence.matcher.nextDeadlineNs(current)?.takeIf { it > tickedAtNs }
    }

    override fun reset() {
        super.reset()
        state = null
        tickedAtNs = Long.MIN_VALUE
    }

    override fun exportState(): AnalyzerState? = state?.let { AnalyzerState.Sequence(it, evidence.toList()) }

    override fun importState(state: AnalyzerState): Boolean {
        if (state !is AnalyzerState.Sequence) return false
        this.state = state.state
        restoreEvidence(state.evidence)
        return true
    }
}

/** A signature analyzer. A finding lists the current event only. */
private class SignatureRunner(
    private val signature: CompiledSignature,
    sim: SimSlot,
    factory: FindingFactory,
    config: SchedulerConfig,
) : AnalyzerRunner(signature, sim, factory, config) {

    override fun onEvent(event: NormalizedEvent, typeName: String, input: StepInput): StepResult = guarded {
        val emission = signature.matcher.onEvent(typeName, input.guard) ?: return@guarded StepResult.NOTHING
        val collector = Collector()
        collector.add(finding(emission, event, input, event.ts_elapsed_ns, listOf(EvidenceRef.of(event)), false))
        collector.result()
    }

    override fun onTick(nowNs: Long, input: StepInput): StepResult = StepResult.NOTHING

    override fun nextDeadlineNs(): Long? = null

    override fun exportState(): AnalyzerState? = null

    override fun importState(state: AnalyzerState): Boolean = false
}

/**
 * A rate analyzer. Each consumed event counts in a sliding window of [SchedulerConfig.rateWindowNs].
 * The rate test runs on each event and fires at most one time per window. A finding lists the
 * latest consumed events.
 */
private class RateRunner(
    private val rate: CompiledRate,
    sim: SimSlot,
    factory: FindingFactory,
    config: SchedulerConfig,
) : AnalyzerRunner(rate, sim, factory, config) {
    private var window = RateWindow(config.rateWindowNs.nanoseconds)
    private var lastFireNs: Long? = null

    override fun onEvent(event: NormalizedEvent, typeName: String, input: StepInput): StepResult = guarded {
        val nowNs = event.ts_elapsed_ns
        // An event older than the window does not count and does not support a finding.
        if (!window.add(nowNs)) return@guarded StepResult.NOTHING
        remember(event)
        val observed = window.count(nowNs).toDouble()
        when (val decision = rate.matcher.test(observed, input.guard)) {
            is RateDecision.Unknown -> StepResult(unknownRateTests = 1)
            is RateDecision.Quiet -> StepResult.NOTHING
            is RateDecision.Fire -> {
                val last = lastFireNs
                if (last != null && nowNs >= last && nowNs - last < config.rateWindowNs) {
                    StepResult.NOTHING
                } else {
                    lastFireNs = nowNs
                    val collector = Collector()
                    collector.add(finding(decision.emission, event, input, nowNs, evidence.toList(), true))
                    collector.result()
                }
            }
        }
    }

    override fun onTick(nowNs: Long, input: StepInput): StepResult = StepResult.NOTHING

    override fun nextDeadlineNs(): Long? = null

    override fun reset() {
        super.reset()
        window = RateWindow(config.rateWindowNs.nanoseconds)
        lastFireNs = null
    }

    override fun exportState(): AnalyzerState? = null

    override fun importState(state: AnalyzerState): Boolean = false
}

/**
 * A Kotlin analyzer. It needs a SIM context, so it skips a step when none is known (also on the
 * device-wide lane). The first skip after a step that ran forgets the state and the evidence,
 * because the analyzer cannot continue over the events it did not see. The reset keeps the history
 * of an analyzer that keeps one ([HistoryAnalyzer]) and drops the rest. A state restored from a
 * checkpoint is kept until the analyzer has run on it.
 *
 * Its findings go through [FindingFactory.normalize]: the descriptor gives the incident type, the
 * signal class, the ID, the version and the gates, and the lane gives the SIM. A finding with no
 * incident type or no evidence is dropped and counted.
 */
private class KotlinRunner(
    compiledKotlin: CompiledKotlin,
    sim: SimSlot,
    factory: FindingFactory,
    config: SchedulerConfig,
) : AnalyzerRunner(compiledKotlin, sim, factory, config) {
    private val analyzer: Analyzer = compiledKotlin.analyzer
    private var state: ByteArray? = null

    // True after a step ran with a SIM context, until the next skip or reset.
    private var ranWithContext = false

    // The time when a tick first has work, found after each step. Null: no time gives work.
    private var deadline: Long? = null

    override fun onEvent(event: NormalizedEvent, typeName: String, input: StepInput): StepResult {
        val ctx = input.simContext ?: return skipNoContext()
        // A step that throws counts as run too: the analyzer has seen the event.
        ranWithContext = true
        val result = guarded {
            val step = analyzer.onEvent(event, ctx, currentState(), event.ts_elapsed_ns)
            accept(step, input, event)
        }
        deadline = findDeadline(event.ts_elapsed_ns, ctx)
        return result
    }

    override fun onTick(nowNs: Long, input: StepInput): StepResult {
        val ctx = input.simContext ?: return skipNoContext()
        ranWithContext = true
        val result = guarded {
            val step = analyzer.onTick(ctx, currentState(), nowNs)
            accept(step, input, event = null)
        }
        // A tick at nowNs did all the work that was due at or before nowNs. A deadline that is not
        // later than nowNs would run the same tick again and again, so it is dropped.
        deadline = findDeadline(nowNs, ctx)?.takeIf { it > nowNs }
        return result
    }

    override fun nextDeadlineNs(): Long? = deadline

    /**
     * The next time a tick has work, from the analyzer itself ([Analyzer.nextDeadlineNs]). The
     * analyzer reads its own windows from its state; the runner never probes it. A throwing call
     * gives no deadline.
     */
    private fun findDeadline(fromNs: Long, ctx: SimContext?): Long? {
        val current = state ?: return null
        return try {
            if (ctx != null) analyzer.nextDeadlineNs(ctx, current, fromNs) else analyzer.nextDeadlineNs(current, fromNs)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            null
        }
    }

    // A reset drops the machine state, as a restart of the phone does. An analyzer that keeps history
    // ([HistoryAnalyzer]) keeps it: the history holds no step in progress, so no machine continues
    // over missing events. Without this the next save would replace the saved history with a
    // smaller one.
    override fun reset() {
        super.reset()
        state = kept(state)
        ranWithContext = false
        deadline = null
    }

    private fun kept(current: ByteArray?): ByteArray? {
        val history = analyzer as? HistoryAnalyzer ?: return null
        if (current == null) return null
        return try {
            history.exportHistory(current)?.let(history::importHistory)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            null
        }
    }

    private fun skipNoContext(): StepResult {
        // A tick with no SIM context cannot run the analyzer, so a deadline that is due would be
        // asked for again at once. The restored state stays; the next step with a context sets it.
        deadline = null
        if (!ranWithContext) return StepResult.NO_CONTEXT
        reset()
        return StepResult(skippedNoContext = true, contextResets = 1)
    }

    override fun exportState(): AnalyzerState? = state?.let { AnalyzerState.Kotlin(it.copyOf(), emptyList()) }

    override fun importState(state: AnalyzerState): Boolean {
        if (state !is AnalyzerState.Kotlin) return false
        this.state = state.bytes.copyOf()
        // The loaded state may hold a window that ended while the app was away: ask for its deadline.
        deadline = findDeadline(0L, null)
        return true
    }

    private fun currentState(): ByteArray = state ?: analyzer.initialState().also { state = it }

    // Builds every normalized finding first, so a bad finding fails the whole step and the state
    // stays unchanged. The event of the step, if any, is the source event of its findings; a tick
    // passes none.
    private fun accept(step: AnalyzerStep, input: StepInput, event: NormalizedEvent?): StepResult {
        val collector = Collector()
        for (f in step.findings) collector.add(factory.normalize(descriptor, f, sim, input.guard, event))
        state = step.state.copyOf()
        return collector.result()
    }
}
