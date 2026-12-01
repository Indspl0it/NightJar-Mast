package dev.nightjar.mast.detection.runtime.exec

import android.os.Debug
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardContext
import nightjar.contract.v1.NormalizedEvent

/**
 * Limits and windows of the analyzer scheduler.
 *
 * @property maxBudgetMs the largest thread-CPU budget of one analyzer for one batch. A descriptor
 *   `budget_ms` above it is held at this value.
 * @property overrunLimit this many budget overruns within [overrunWindowNs] move an analyzer to
 *   its throttled lane.
 * @property overrunWindowNs the window of [overrunLimit], in nanoseconds of elapsed real time.
 * @property throttledQueueCapacity the size of the queue of one throttled analyzer on one SIM.
 *   When it is full, the analyzer is marked degraded.
 * @property simQueueCapacity the size of the input queue of one SIM lane. When it is full, a new
 *   event for that SIM is dropped and counted, so the bus is never blocked.
 * @property maxBatch the most events that one SIM lane takes from its queue for one batch.
 * @property throttledStepsPerBatch the most throttled steps that a SIM lane runs after each
 *   batch. When the input queue is empty, the lane runs this many per round until the throttled
 *   queues are empty.
 * @property tickIntervalNs the step of the virtual clock of a replay. A live SIM lane has no tick: it
 *   waits for events and for the next analyzer deadline.
 * @property maxStepFailures after this many failed steps an analyzer is disabled on that SIM.
 * @property rateWindowNs the counting window of a rate analyzer. A rate analyzer fires at most
 *   one time per window on one SIM.
 * @property maxEvidence the most evidence events that one finding of a declarative analyzer lists.
 * @property maxSimLanes the most SIM lanes (device-wide included). An event for another SIM index
 *   is dropped and counted.
 */
data class SchedulerConfig(
    val maxBudgetMs: Int = DEFAULT_MAX_BUDGET_MS,
    val overrunLimit: Int = DEFAULT_OVERRUN_LIMIT,
    val overrunWindowNs: Long = DEFAULT_OVERRUN_WINDOW_NS,
    val throttledQueueCapacity: Int = DEFAULT_THROTTLED_QUEUE,
    val simQueueCapacity: Int = DEFAULT_SIM_QUEUE,
    val maxBatch: Int = DEFAULT_MAX_BATCH,
    val throttledStepsPerBatch: Int = DEFAULT_THROTTLED_STEPS,
    val tickIntervalNs: Long = DEFAULT_TICK_INTERVAL_NS,
    val maxStepFailures: Int = DEFAULT_MAX_STEP_FAILURES,
    val rateWindowNs: Long = DEFAULT_RATE_WINDOW_NS,
    val maxEvidence: Int = DEFAULT_MAX_EVIDENCE,
    val maxSimLanes: Int = DEFAULT_MAX_SIM_LANES,
) {
    init {
        require(maxBudgetMs >= 1) { "The budget limit must be at least 1 ms: $maxBudgetMs" }
        require(overrunLimit >= 1) { "The overrun limit must be at least 1: $overrunLimit" }
        require(overrunWindowNs > 0) { "The overrun window must be positive: $overrunWindowNs" }
        require(throttledQueueCapacity >= 1) { "The throttled queue must hold at least one event." }
        require(simQueueCapacity >= 1) { "The SIM queue must hold at least one event." }
        require(maxBatch >= 1) { "A batch must hold at least one event: $maxBatch" }
        require(throttledStepsPerBatch >= 1) { "At least one throttled step must run per batch." }
        require(tickIntervalNs >= NANOS_PER_MILLI) { "The tick interval must be at least 1 ms: $tickIntervalNs" }
        require(maxStepFailures >= 1) { "At least one failure must be allowed: $maxStepFailures" }
        require(rateWindowNs > 0) { "The rate window must be positive: $rateWindowNs" }
        require(maxEvidence >= 1) { "A finding must list at least one evidence event: $maxEvidence" }
        require(maxSimLanes >= 1) { "At least one SIM lane must fit: $maxSimLanes" }
    }

    /** The budget of an analyzer whose descriptor gives [budgetMs], in nanoseconds. */
    fun budgetNs(budgetMs: Int): Long = budgetMs.coerceIn(1, maxBudgetMs).toLong() * NANOS_PER_MILLI

    companion object {
        const val NANOS_PER_MILLI: Long = 1_000_000L
        const val NANOS_PER_SECOND: Long = 1_000_000_000L
        const val DEFAULT_MAX_BUDGET_MS: Int = 10
        const val DEFAULT_OVERRUN_LIMIT: Int = 3
        const val DEFAULT_OVERRUN_WINDOW_NS: Long = 60 * NANOS_PER_SECOND
        const val DEFAULT_THROTTLED_QUEUE: Int = 1024
        const val DEFAULT_SIM_QUEUE: Int = 4096
        const val DEFAULT_MAX_BATCH: Int = 64
        const val DEFAULT_THROTTLED_STEPS: Int = 8
        const val DEFAULT_TICK_INTERVAL_NS: Long = NANOS_PER_SECOND
        const val DEFAULT_MAX_STEP_FAILURES: Int = 5
        const val DEFAULT_RATE_WINDOW_NS: Long = 3600 * NANOS_PER_SECOND
        const val DEFAULT_MAX_EVIDENCE: Int = 16
        const val DEFAULT_MAX_SIM_LANES: Int = 8
    }
}

/**
 * Elapsed real time in nanoseconds since boot, the clock of the event times. Production gives
 * `SystemClock.elapsedRealtimeNanos()`. Tests and replay give a fixed or recorded time.
 */
fun interface MonotonicClock {
    fun elapsedNanos(): Long
}

/** Wall-clock time in milliseconds since the Unix epoch. Only for the finding display time. */
fun interface WallClock {
    fun nowMillis(): Long
}

/**
 * The CPU time of the calling thread, in nanoseconds. A negative value means the device cannot
 * measure it. The scheduler then uses the elapsed time of the step, which is never less than the
 * CPU time, so a slow analyzer is never missed.
 */
fun interface ThreadCpuClock {
    fun threadCpuNanos(): Long

    companion object {
        /** The Android thread CPU clock. It gives -1 on a device that cannot measure it. */
        // An object, not a lambda: the lint opt-in check crashes on a lambda of this interface
        // inside its own companion.
        val ANDROID: ThreadCpuClock = object : ThreadCpuClock {
            override fun threadCpuNanos(): Long = Debug.threadCpuTimeNanos()
        }
    }
}

/**
 * The context snapshots that analyzers read. Production reads the context service. Tests and
 * replay give recorded snapshots, so two runs give the same findings.
 *
 * Both methods must return quickly and must not do I/O. When one throws, the scheduler counts it
 * and uses "not known": no SIM context, and a guard context that knows nothing.
 */
interface AnalyzerContextSource {
    /** The current context of [sim], or null when it is not known or [sim] is the device. */
    fun simContext(sim: SimSlot): SimContext?

    /**
     * The guard context for one step: the fields of [event] (null for a timer tick) and the
     * context functions of [sim].
     */
    fun guardContext(event: NormalizedEvent?, sim: SimSlot, simContext: SimContext?): GuardContext

    companion object {
        /** A source that knows nothing. Kotlin analyzers then skip every step. */
        val NOTHING_KNOWN: AnalyzerContextSource = object : AnalyzerContextSource {
            override fun simContext(sim: SimSlot): SimContext? = null

            override fun guardContext(event: NormalizedEvent?, sim: SimSlot, simContext: SimContext?): GuardContext =
                GuardContext.NOTHING_KNOWN
        }
    }
}

/**
 * Takes the findings of the scheduler, in order per SIM. It may suspend: then only the lane of
 * that SIM waits, and the bus is never blocked, because each SIM lane has its own bounded queue.
 */
fun interface FindingSink {
    suspend fun accept(findings: List<Finding>)
}
