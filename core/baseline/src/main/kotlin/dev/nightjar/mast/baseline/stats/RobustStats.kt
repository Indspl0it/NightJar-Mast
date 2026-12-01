package dev.nightjar.mast.baseline.stats

import kotlin.math.abs

/**
 * Robust location and spread: the median and the median absolute deviation (MAD).
 *
 * Values that are not finite (NaN or infinite) are left out. When no finite value is left, the
 * result is NaN, which callers map to an unknown state.
 */
internal object RobustStats {
    /**
     * The factor that makes the MAD a consistent estimate of the standard deviation for normal
     * data: 1 / Φ⁻¹(3/4).
     */
    const val MAD_TO_SIGMA: Double = 1.482602218505602

    /** Returns the median of the finite values in [values], or NaN when there are none. */
    fun median(values: DoubleArray): Double {
        val finite = values.filter { it.isFinite() }.sorted()
        if (finite.isEmpty()) return Double.NaN
        val mid = finite.size / 2
        return if (finite.size % 2 == 1) {
            finite[mid]
        } else {
            // Halves first, so that two large values never overflow to infinity.
            finite[mid - 1] / 2.0 + finite[mid] / 2.0
        }
    }

    /**
     * Returns the median absolute deviation of the finite values in [values] around their median,
     * or NaN when there are none.
     */
    fun mad(values: DoubleArray): Double {
        val center = median(values)
        if (center.isNaN()) return Double.NaN
        val deviations = values.filter { it.isFinite() }.map { abs(it - center) }.toDoubleArray()
        return median(deviations)
    }
}
