package dev.nightjar.mast.detection.dsl

import java.util.concurrent.atomic.AtomicLong

/**
 * Why an evaluation stopped before it had a result.
 *
 * @property counterName The name of the counter that counts these stops.
 */
enum class GuardStop(val counterName: String) {
    /** The evaluation used more steps than the step limit. */
    STEP_LIMIT(GuardCounters.STEP_LIMIT),

    /** The evaluation used more time than its budget. */
    TIME_BUDGET(GuardCounters.TIME_BUDGET),
}

/**
 * Counters of the guard evaluator. One instance can be shared by all evaluators and threads.
 */
class GuardCounters {
    private val stepLimit = AtomicLong()
    private val timeBudget = AtomicLong()
    private val contextError = AtomicLong()

    /** The value of the counter [name], or 0 when there is no such counter. */
    fun count(name: String): Long = when (name) {
        STEP_LIMIT -> stepLimit.get()
        TIME_BUDGET -> timeBudget.get()
        CONTEXT_ERROR -> contextError.get()
        else -> 0L
    }

    /** All counters by name. */
    fun snapshot(): Map<String, Long> = linkedMapOf(
        STEP_LIMIT to stepLimit.get(),
        TIME_BUDGET to timeBudget.get(),
        CONTEXT_ERROR to contextError.get(),
    )

    internal fun recordStop(stop: GuardStop) {
        when (stop) {
            GuardStop.STEP_LIMIT -> stepLimit.incrementAndGet()
            GuardStop.TIME_BUDGET -> timeBudget.incrementAndGet()
        }
    }

    internal fun recordContextError() {
        contextError.incrementAndGet()
    }

    companion object {
        /** Evaluations stopped by the step limit. Each one gave false (or no severity). */
        const val STEP_LIMIT: String = "dsl_step_limit"

        /** Evaluations stopped by the time budget. Each one gave false (or no severity). */
        const val TIME_BUDGET: String = "dsl_time_budget"

        /** Context calls that threw. Each one gave an unknown value. */
        const val CONTEXT_ERROR: String = "dsl_context_error"
    }
}
