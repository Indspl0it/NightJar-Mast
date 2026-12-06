package dev.nightjar.mast.baseline.stats

/**
 * Settings of the baseline statistics.
 *
 * @property maxKeys The most keys held in memory. When a new key does not fit, the key updated
 *   longest ago with no unsaved change is removed (else the key updated longest ago) and counted
 *   in [BaselineCounters.evictedKeys]. Its saved bins stay in the store and merge when it comes back.
 * @property learningDays A key is learning until it holds data on this many distinct days. 1 to
 *   [BaselineStats.WEEKS_KEPT] x 7.
 * @property minSlots The fewest weekly slots with enough data that a bin needs before it gives a
 *   value. 1 to [BaselineStats.WEEKS_KEPT].
 * @property minCoverage A time-based weekly slot is used only when its observed time is at least
 *   this part of the bin period (above 0, at most 1).
 * @property minTrials A ratio slot is used only when it holds at least this many trials.
 * @property bandWidth The robust band is the median plus or minus this many robust standard
 *   deviations (1.4826 x MAD).
 * @property ewmaAlphaPerDay The weight of one day in the slow drift average (above 0, below 1).
 * @property minExpectedRate The lowest expected rate (per metric unit) for a count or amount
 *   metric. A median below it is raised to it, so that a quiet bin with a zero median does not
 *   give a probability of 0 for one event.
 * @property minExpectedRatio The lowest expected proportion for a ratio metric (above 0, below 1).
 * @property minRelativeScale The robust standard deviation is at least this part of the median.
 * @property futureToleranceMs A sample time up to this far after the clock time is accepted.
 *   A later sample is dropped and counted.
 */
data class BaselineConfig(
    val maxKeys: Int = DEFAULT_MAX_KEYS,
    val learningDays: Int = DEFAULT_LEARNING_DAYS,
    val minSlots: Int = DEFAULT_MIN_SLOTS,
    val minCoverage: Double = DEFAULT_MIN_COVERAGE,
    val minTrials: Long = DEFAULT_MIN_TRIALS,
    val bandWidth: Double = DEFAULT_BAND_WIDTH,
    val ewmaAlphaPerDay: Double = DEFAULT_EWMA_ALPHA_PER_DAY,
    val minExpectedRate: Double = DEFAULT_MIN_EXPECTED_RATE,
    val minExpectedRatio: Double = DEFAULT_MIN_EXPECTED_RATIO,
    val minRelativeScale: Double = DEFAULT_MIN_RELATIVE_SCALE,
    val futureToleranceMs: Long = DEFAULT_FUTURE_TOLERANCE_MS,
) {
    init {
        require(maxKeys in 1..MAX_KEYS_LIMIT) { "maxKeys must be 1 to $MAX_KEYS_LIMIT: $maxKeys" }
        require(learningDays in 1..BaselineStats.WEEKS_KEPT * BinCalendar.DAYS_PER_WEEK) {
            "learningDays must be 1 to ${BaselineStats.WEEKS_KEPT * BinCalendar.DAYS_PER_WEEK}: $learningDays"
        }
        require(minSlots in 1..BaselineStats.WEEKS_KEPT) { "minSlots must be 1 to ${BaselineStats.WEEKS_KEPT}: $minSlots" }
        require(minCoverage.isFinite() && minCoverage > 0.0 && minCoverage <= 1.0) {
            "minCoverage must be above 0 and at most 1: $minCoverage"
        }
        require(minTrials >= 1L) { "minTrials must be 1 or more: $minTrials" }
        require(bandWidth.isFinite() && bandWidth > 0.0) { "bandWidth must be a positive number: $bandWidth" }
        require(ewmaAlphaPerDay.isFinite() && ewmaAlphaPerDay > 0.0 && ewmaAlphaPerDay < 1.0) {
            "ewmaAlphaPerDay must be above 0 and below 1: $ewmaAlphaPerDay"
        }
        require(minExpectedRate.isFinite() && minExpectedRate > 0.0) {
            "minExpectedRate must be a positive number: $minExpectedRate"
        }
        require(minExpectedRatio.isFinite() && minExpectedRatio > 0.0 && minExpectedRatio < 1.0) {
            "minExpectedRatio must be above 0 and below 1: $minExpectedRatio"
        }
        require(minRelativeScale.isFinite() && minRelativeScale >= 0.0) {
            "minRelativeScale must be 0 or more: $minRelativeScale"
        }
        require(futureToleranceMs in 0L..BinCalendar.DAY_MS) {
            "futureToleranceMs must be 0 to one day: $futureToleranceMs"
        }
    }

    companion object {
        const val DEFAULT_MAX_KEYS: Int = 256
        const val MAX_KEYS_LIMIT: Int = 4096
        /** Days of data before a key stops learning. One value with the area learning (3 days). */
        const val DEFAULT_LEARNING_DAYS: Int = 3
        const val DEFAULT_MIN_SLOTS: Int = 1
        const val DEFAULT_MIN_COVERAGE: Double = 0.25
        const val DEFAULT_MIN_TRIALS: Long = 1L
        const val DEFAULT_BAND_WIDTH: Double = 3.0
        const val DEFAULT_EWMA_ALPHA_PER_DAY: Double = 0.1
        const val DEFAULT_MIN_EXPECTED_RATE: Double = 0.5
        const val DEFAULT_MIN_EXPECTED_RATIO: Double = 0.01
        const val DEFAULT_MIN_RELATIVE_SCALE: Double = 0.1
        const val DEFAULT_FUTURE_TOLERANCE_MS: Long = 300_000L
    }
}
