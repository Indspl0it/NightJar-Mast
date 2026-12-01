package dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/** The binomial upper tail and the z score of a count of successes. Pure, never throws. */
internal object BinomialTail {
    /**
     * P(X >= [k]) for X ~ Binomial([n], [p]), or null when the inputs are not valid ([n] below 0,
     * [k] outside 0..[n], [p] not finite or outside 0..1).
     *
     * A [k] at or below the mean n x p is never unusual, so the result is 1 there. Above the mean
     * the terms fall with each step, so the sum starts at the largest term and stops when a term
     * no longer changes the sum. The work is at most [n] - [k] steps.
     */
    fun upperTail(k: Int, n: Int, p: Double): Double? {
        if (n < 0 || k < 0 || k > n || !p.isFinite() || p < 0.0 || p > 1.0) return null
        if (k == 0) return 1.0
        if (p == 0.0) return 0.0
        if (p == 1.0) return 1.0
        if (k <= n * p) return 1.0
        // ln C(n, k) = sum over i in 1..k of ln((n - k + i) / i).
        var logStart = 0.0
        for (i in 1..k) logStart += ln((n - k + i).toDouble() / i)
        logStart += k * ln(p) + (n - k) * ln(1.0 - p)
        val first = exp(logStart)
        if (first == 0.0) return 0.0
        val odds = p / (1.0 - p)
        var term = first
        var sum = first
        var i = k
        while (i < n) {
            term *= (n - i).toDouble() / (i + 1) * odds
            if (term <= sum * NEGLIGIBLE) break
            sum += term
            i++
        }
        return sum.coerceIn(0.0, 1.0)
    }

    /** (k - n p) / sqrt(n p (1 - p)), or null when the spread is 0 or the inputs are not valid. */
    fun zScore(k: Int, n: Int, p: Double): Double? {
        if (n <= 0 || k < 0 || !p.isFinite() || p <= 0.0 || p >= 1.0) return null
        val spread = sqrt(n * p * (1.0 - p))
        if (spread == 0.0 || !spread.isFinite()) return null
        return (k - n * p) / spread
    }

    private const val NEGLIGIBLE: Double = 1e-17
}
