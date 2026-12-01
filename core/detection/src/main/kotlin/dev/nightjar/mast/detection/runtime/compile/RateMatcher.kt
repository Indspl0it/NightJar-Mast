package dev.nightjar.mast.detection.runtime.compile

import dev.nightjar.mast.core.api.analyzer.descriptor.RateSpec
import dev.nightjar.mast.core.api.analyzer.descriptor.RateTest
import dev.nightjar.mast.detection.dsl.CompiledSeverity
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.dsl.GuardEvaluator
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * The result of one rate test.
 */
sealed interface RateDecision {
    /**
     * The rate is unusual for the baseline.
     *
     * @property emission The finding.
     * @property statistic The tail probability (poisson, binomial) or the ratio to the baseline
     *   (ewma).
     */
    data class Fire(val emission: Emission, val statistic: Double) : RateDecision

    /** The rate is usual for the baseline. [statistic] is as for [Fire]. */
    data class Quiet(val statistic: Double) : RateDecision

    /**
     * The test has no answer: the observed value is not valid, or the baseline is not known or
     * gave a value out of range. An unknown test never makes a finding and never reads as usual.
     *
     * @property why What was missing, for the health counters.
     */
    data class Unknown(val why: String) : RateDecision
}

/**
 * The rate test of a rate analyzer and its emit.
 *
 * For `poisson` and `binomial` the matcher asks the baseline for the tail probability of the
 * observed value and fires when it is at most `threshold`. For `ewma` it asks for the ratio of the
 * observed value to the baseline and fires when it is at least `threshold`. The baseline is the
 * descriptor `baseline` ID. The scheduler counts events with a [RateWindow] and passes the count.
 *
 * The matcher has no state. One instance serves every SIM and thread.
 */
class RateMatcher internal constructor(
    /** The rate settings of the descriptor. */
    val spec: RateSpec,
    private val reason: String,
    private val severity: CompiledSeverity,
    private val evaluator: GuardEvaluator,
    private val budgetMs: Int,
) {
    /**
     * Tests [observed], the metric value in the current window.
     *
     * @param context What the baseline and the severity read.
     * @throws CancellationException only to pass on a cancellation from [context].
     */
    fun test(observed: Double, context: GuardContext): RateDecision {
        if (!observed.isFinite() || observed < 0.0) return RateDecision.Unknown("observed value is not valid")
        return when (spec.test) {
            RateTest.POISSON, RateTest.BINOMIAL -> {
                val tail = ask { context.baselineTail(spec.baseline, observed) }
                    ?: return RateDecision.Unknown("baseline tail is not known")
                if (!tail.isFinite() || tail < 0.0 || tail > 1.0) return RateDecision.Unknown("baseline tail is out of range")
                if (tail <= spec.threshold) fire(tail, context) else RateDecision.Quiet(tail)
            }
            RateTest.EWMA -> {
                val ratio = ask { context.baselineRatio(spec.baseline, observed) }
                    ?: return RateDecision.Unknown("baseline ratio is not known")
                if (!ratio.isFinite() || ratio < 0.0) return RateDecision.Unknown("baseline ratio is out of range")
                if (ratio >= spec.threshold) fire(ratio, context) else RateDecision.Quiet(ratio)
            }
        }
    }

    private fun fire(statistic: Double, context: GuardContext): RateDecision =
        RateDecision.Fire(emissionOf(reason, severity, null, context, evaluator, budgetMs), statistic)

    // A baseline that throws gives no answer. A cancellation is passed on.
    private inline fun ask(block: () -> Double?): Double? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        null
    }
}

/**
 * A sliding count of events over a fixed window, in a fixed number of buckets, so its memory does
 * not grow with the event rate. The count is exact to within one bucket at the old end of the
 * window. Times are in nanoseconds of elapsed real time since boot.
 *
 * An event older than the window is dropped and counted in [dropped]. An event that is late but
 * still in the window goes into its own bucket, so order does not matter inside the window.
 * One instance belongs to one analyzer and SIM. It is not thread-safe, like the per-SIM lane
 * that owns it.
 *
 * @param window The window length. More than zero.
 * @param bucketCount The number of buckets, from 1 to [MAX_BUCKETS].
 */
class RateWindow(window: Duration, bucketCount: Int = DEFAULT_BUCKETS) {
    private val buckets: Int
    private val bucketNs: Long
    private val counts: LongArray
    private var newest: Long = 0L
    private var started: Boolean = false

    /** The number of events that were older than the window. */
    var dropped: Long = 0L
        private set

    init {
        require(window.isPositive() && window.isFinite()) { "The window must be more than zero and finite." }
        require(bucketCount in 1..MAX_BUCKETS) { "The bucket count must be from 1 to $MAX_BUCKETS." }
        buckets = bucketCount
        val windowNs = window.inWholeNanoseconds
        // Round up, so the buckets together cover at least the window.
        bucketNs = maxOf(1L, windowNs / bucketCount + if (windowNs % bucketCount == 0L) 0L else 1L)
        counts = LongArray(bucketCount)
    }

    /** Adds one event at [atNs]. Returns false when the event is older than the window. */
    fun add(atNs: Long): Boolean {
        val bucket = Math.floorDiv(atNs, bucketNs)
        advanceTo(bucket)
        if (isOlderThanWindow(bucket)) {
            dropped = if (dropped == Long.MAX_VALUE) dropped else dropped + 1
            return false
        }
        val index = Math.floorMod(bucket, buckets.toLong()).toInt()
        counts[index] = if (counts[index] == Long.MAX_VALUE) Long.MAX_VALUE else counts[index] + 1
        return true
    }

    /** The number of events in the window that ends at [nowNs]. */
    fun count(nowNs: Long): Long {
        advanceTo(Math.floorDiv(nowNs, bucketNs))
        var sum = 0L
        for (value in counts) {
            sum = if (Long.MAX_VALUE - sum < value) Long.MAX_VALUE else sum + value
        }
        return sum
    }

    /** Empties the window. [dropped] is kept. */
    fun clear() {
        counts.fill(0L)
        started = false
    }

    // True when [bucket] is at least [buckets] buckets before the newest one. A difference that
    // overflows is very large, so the bucket is old.
    private fun isOlderThanWindow(bucket: Long): Boolean {
        if (bucket >= newest) return false
        val diff = newest - bucket
        return diff < 0L || diff >= buckets
    }

    // Moves the newest bucket forward to [bucket] and empties the buckets that left the window.
    // A time earlier than the newest bucket never moves the window back.
    private fun advanceTo(bucket: Long) {
        if (!started) {
            started = true
            newest = bucket
            return
        }
        if (bucket <= newest) return
        val gap = bucket - newest
        if (gap < 0L || gap >= buckets) {
            counts.fill(0L)
        } else {
            var b = newest + 1
            while (b <= bucket) {
                counts[Math.floorMod(b, buckets.toLong()).toInt()] = 0L
                b++
            }
        }
        newest = bucket
    }

    companion object {
        /** The default number of buckets. */
        const val DEFAULT_BUCKETS: Int = 60

        /** The largest number of buckets. */
        const val MAX_BUCKETS: Int = 3600
    }
}
