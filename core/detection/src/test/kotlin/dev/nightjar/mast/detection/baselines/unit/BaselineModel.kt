package dev.nightjar.mast.detection.baselines.unit

import dev.nightjar.mast.detection.incident_correlator.unit.ConfigYaml
import dev.nightjar.mast.detection.incident_correlator.unit.double
import dev.nightjar.mast.detection.incident_correlator.unit.int
import dev.nightjar.mast.detection.incident_correlator.unit.text
import kotlin.math.exp
import kotlin.math.ln

/**
 * A reference model of the baseline rules, built only from the settings in `baselines.yaml`. The
 * config and validation checks of this module use it. The detection module cannot depend on the
 * baseline engine, so the design scenarios run through the real engine in the replay module tests.
 */
internal class BaselineSettings(val config: Map<String, Any>) {
    val learningDays: Int = config.int("learning_days")
    val pThreshold: Double = config.double("p_threshold")
    val minMultiplier: Double = config.double("min_multiplier")

    init {
        check(config.text("test") == "poisson_tail") { "The model knows only the Poisson tail test" }
        check(config.text("bins") == "weekday_x_hour") { "The model knows only weekday x hour bins" }
    }

    /** True while a key with data on [daysWithData] distinct days still learns. */
    fun learning(daysWithData: Int): Boolean = daysWithData < learningDays

    /**
     * True when [count] in one bin is above a baseline of [baselineMean] per bin: at least
     * [minMultiplier] times the baseline, and a Poisson tail probability below [pThreshold]. A
     * baseline that is zero, negative or not a number is not known, and nothing counts as above it.
     */
    fun aboveBaseline(count: Long, baselineMean: Double): Boolean {
        if (count < 0 || !(baselineMean > 0.0) || baselineMean.isInfinite()) return false
        if (count < minMultiplier * baselineMean) return false
        val tail = poissonTail(count, baselineMean) ?: return false
        return tail < pThreshold
    }

    /** The class that a rate signal of [raw] class keeps: information only while the key learns. */
    fun cappedClass(raw: String, daysWithData: Int): String = if (learning(daysWithData)) "info" else raw

    companion object {
        fun shipped(): BaselineSettings = BaselineSettings(ConfigYaml.read("baselines"))

        /**
         * P(X >= [k]) for X ~ Poisson([mean]), or null when [mean] is not a positive finite number
         * or [k] is negative. The sum runs in log space, so a large [k] does not overflow.
         */
        fun poissonTail(k: Long, mean: Double): Double? {
            if (k < 0 || k > MAX_K || !(mean > 0.0) || mean.isInfinite()) return null
            if (k == 0L) return 1.0
            val lnMean = ln(mean)
            var lnTerm = -mean + k * lnMean - lnFactorial(k)
            var sum = 0.0
            var i = k
            var steps = 0
            // The terms fall once i is above the mean. Stop when they no longer change the sum,
            // with a hard step limit.
            while (steps < MAX_STEPS) {
                val term = exp(lnTerm)
                sum += term
                if (i > mean && term <= sum * 1e-17) break
                i++
                steps++
                lnTerm += lnMean - ln(i.toDouble())
            }
            return sum.coerceIn(0.0, 1.0)
        }

        private fun lnFactorial(n: Long): Double {
            var total = 0.0
            var i = 2L
            while (i <= n) {
                total += ln(i.toDouble())
                i++
            }
            return total
        }

        private const val MAX_STEPS = 1_000_000

        /** The largest count that the tail sum takes, so the factorial loop stays bounded. */
        private const val MAX_K = 10_000_000L
    }
}
