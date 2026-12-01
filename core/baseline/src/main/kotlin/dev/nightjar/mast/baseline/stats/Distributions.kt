package dev.nightjar.mast.baseline.stats

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Upper-tail probabilities for the significance tests.
 *
 * Every function works in log space where products can overflow, caps its iterations, and gives
 * NaN for an input that is not valid or a series that does not converge. Callers map NaN to an
 * unknown state, never to "normal".
 */
internal object Distributions {
    /** Above this mean (Poisson) or trial count (binomial) the normal approximation is used. */
    const val NORMAL_APPROXIMATION_LIMIT: Double = 1.0e5

    private const val MAX_ITERATIONS = 20_000
    private const val EPS = 1.0e-15
    private const val FP_MIN = 1.0e-300
    private const val HALF_LN_TWO_PI = 0.9189385332046728
    private const val LANCZOS_G = 7.0
    private val LANCZOS = doubleArrayOf(
        0.99999999999980993,
        676.5203681218851,
        -1259.1392167224028,
        771.32342877765313,
        -176.61502916214059,
        12.507343278686905,
        -0.13857109526572012,
        9.9843695780195716e-6,
        1.5056327351493116e-7,
    )

    /**
     * Returns P(X ≥ [k]) for X ~ Poisson([lambda]).
     *
     * [k] ≤ 0 gives 1. [lambda] = 0 gives 0 for [k] ≥ 1. A negative or non-finite [lambda] gives NaN.
     */
    fun poissonUpperTail(k: Long, lambda: Double): Double {
        if (!lambda.isFinite() || lambda < 0.0) return Double.NaN
        if (k <= 0L) return 1.0
        if (lambda == 0.0) return 0.0
        if (lambda > NORMAL_APPROXIMATION_LIMIT) {
            // Continuity-corrected normal approximation. The error is small at this mean.
            return normalUpperTail((k.toDouble() - 0.5 - lambda) / sqrt(lambda))
        }
        return regularizedGammaP(k.toDouble(), lambda)
    }

    /**
     * Returns P(X ≥ [k]) for X ~ Binomial([n], [p]).
     *
     * [k] ≤ 0 gives 1. [k] > [n] gives 0. A negative [n] or a [p] outside 0..1 gives NaN.
     */
    fun binomialUpperTail(k: Long, n: Long, p: Double): Double {
        if (n < 0L || !p.isFinite() || p < 0.0 || p > 1.0) return Double.NaN
        if (k <= 0L) return 1.0
        if (k > n) return 0.0
        if (p == 0.0) return 0.0
        if (p == 1.0) return 1.0
        if (n.toDouble() > NORMAL_APPROXIMATION_LIMIT) {
            val mean = n.toDouble() * p
            val sd = sqrt(mean * (1.0 - p))
            if (sd == 0.0) return Double.NaN
            return normalUpperTail((k.toDouble() - 0.5 - mean) / sd)
        }
        // P(X >= k) = I_p(k, n - k + 1).
        return regularizedBeta(p, k.toDouble(), (n - k + 1).toDouble())
    }

    /** Returns P(Z ≥ [z]) for a standard normal Z. NaN gives NaN. */
    fun normalUpperTail(z: Double): Double {
        if (z.isNaN()) return Double.NaN
        if (z == Double.POSITIVE_INFINITY) return 0.0
        if (z == Double.NEGATIVE_INFINITY) return 1.0
        return 0.5 * erfc(z / SQRT_TWO)
    }

    /** Returns ln Γ([x]) for [x] > 0 (Lanczos, relative error near 1e-15), or NaN otherwise. */
    fun logGamma(x: Double): Double {
        if (!x.isFinite() || x <= 0.0) return Double.NaN
        if (x < 0.5) {
            // Reflection: Γ(x) Γ(1 - x) = π / sin(π x).
            return ln(Math.PI / abs(sin(Math.PI * x))) - logGamma(1.0 - x)
        }
        val z = x - 1.0
        var sum = LANCZOS[0]
        for (i in 1 until LANCZOS.size) {
            sum += LANCZOS[i] / (z + i)
        }
        val t = z + LANCZOS_G + 0.5
        return HALF_LN_TWO_PI + (z + 0.5) * ln(t) - t + ln(sum)
    }

    /** Returns the regularized lower incomplete gamma P([a], [x]) for [a] > 0, [x] ≥ 0. */
    fun regularizedGammaP(a: Double, x: Double): Double {
        if (!a.isFinite() || !x.isFinite() || a <= 0.0 || x < 0.0) return Double.NaN
        if (x == 0.0) return 0.0
        val logPrefix = -x + a * ln(x) - logGamma(a)
        if (logPrefix.isNaN()) return Double.NaN
        return if (x < a + 1.0) {
            val series = gammaSeries(a, x)
            if (series.isNaN()) Double.NaN else (series * exp(logPrefix)).coerceIn(0.0, 1.0)
        } else {
            val fraction = gammaContinuedFraction(a, x)
            if (fraction.isNaN()) Double.NaN else (1.0 - fraction * exp(logPrefix)).coerceIn(0.0, 1.0)
        }
    }

    /** Returns the regularized incomplete beta I_[x]([a], [b]) for [a], [b] > 0 and 0 ≤ [x] ≤ 1. */
    fun regularizedBeta(x: Double, a: Double, b: Double): Double {
        if (!x.isFinite() || !a.isFinite() || !b.isFinite() || a <= 0.0 || b <= 0.0 || x < 0.0 || x > 1.0) {
            return Double.NaN
        }
        if (x == 0.0) return 0.0
        if (x == 1.0) return 1.0
        val logFront = logGamma(a + b) - logGamma(a) - logGamma(b) + a * ln(x) + b * ln(1.0 - x)
        if (logFront.isNaN()) return Double.NaN
        val front = exp(logFront)
        return if (x < (a + 1.0) / (a + b + 2.0)) {
            val fraction = betaContinuedFraction(a, b, x)
            if (fraction.isNaN()) Double.NaN else (front * fraction / a).coerceIn(0.0, 1.0)
        } else {
            val fraction = betaContinuedFraction(b, a, 1.0 - x)
            if (fraction.isNaN()) Double.NaN else (1.0 - front * fraction / b).coerceIn(0.0, 1.0)
        }
    }

    /** Returns the smallest whole count k with k ≥ [x], or null when [x] is not a finite value ≥ 0. */
    fun countAtLeast(x: Double): Long? {
        if (!x.isFinite() || x < 0.0) return null
        val up = ceil(x)
        return if (up >= Long.MAX_VALUE.toDouble()) Long.MAX_VALUE else up.toLong()
    }

    private fun gammaSeries(a: Double, x: Double): Double {
        var ap = a
        var delta = 1.0 / a
        var sum = delta
        repeat(MAX_ITERATIONS) {
            ap += 1.0
            delta *= x / ap
            sum += delta
            if (abs(delta) < abs(sum) * EPS) return sum
        }
        return Double.NaN
    }

    private fun gammaContinuedFraction(a: Double, x: Double): Double {
        var b = x + 1.0 - a
        var c = 1.0 / FP_MIN
        var d = 1.0 / b
        var h = d
        for (i in 1..MAX_ITERATIONS) {
            val an = -i * (i - a)
            b += 2.0
            d = an * d + b
            if (abs(d) < FP_MIN) d = FP_MIN
            c = b + an / c
            if (abs(c) < FP_MIN) c = FP_MIN
            d = 1.0 / d
            val delta = d * c
            h *= delta
            if (abs(delta - 1.0) < EPS) return h
        }
        return Double.NaN
    }

    private fun betaContinuedFraction(a: Double, b: Double, x: Double): Double {
        val qab = a + b
        val qap = a + 1.0
        val qam = a - 1.0
        var c = 1.0
        var d = 1.0 - qab * x / qap
        if (abs(d) < FP_MIN) d = FP_MIN
        d = 1.0 / d
        var h = d
        for (m in 1..MAX_ITERATIONS) {
            val m2 = 2.0 * m
            var aa = m * (b - m) * x / ((qam + m2) * (a + m2))
            d = 1.0 + aa * d
            if (abs(d) < FP_MIN) d = FP_MIN
            c = 1.0 + aa / c
            if (abs(c) < FP_MIN) c = FP_MIN
            d = 1.0 / d
            h *= d * c
            aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
            d = 1.0 + aa * d
            if (abs(d) < FP_MIN) d = FP_MIN
            c = 1.0 + aa / c
            if (abs(c) < FP_MIN) c = FP_MIN
            d = 1.0 / d
            val delta = d * c
            h *= delta
            if (abs(delta - 1.0) < EPS) return h
        }
        return Double.NaN
    }

    /** Complementary error function (Chebyshev fit, relative error below 1.2e-7). */
    private fun erfc(x: Double): Double {
        val z = abs(x)
        val t = 1.0 / (1.0 + 0.5 * z)
        val poly = -z * z - 1.26551223 + t * (
            1.00002368 + t * (
                0.37409196 + t * (
                    0.09678418 + t * (
                        -0.18628806 + t * (
                            0.27886807 + t * (
                                -1.13520398 + t * (1.48851587 + t * (-0.82215223 + t * 0.17087277))
                                )
                            )
                        )
                    )
                )
            )
        val ans = t * exp(poly)
        return if (x >= 0.0) ans else 2.0 - ans
    }

    private val SQRT_TWO = sqrt(2.0)
}
