package dev.nightjar.mast.baseline.stats

import kotlin.math.min
import kotlin.math.pow

/**
 * The weekly slots of one key: for each bin, [BaselineStats.WEEKS_KEPT] slots, one per week.
 *
 * The size is fixed when the key is made (bins x weeks), so a key never grows. A slot holds the
 * week it belongs to, a count (events, amount or successes) and an exposure (observed
 * milliseconds, or trials for a ratio metric). Not thread safe: [BaselineStats] holds its lock
 * around every call.
 */
internal class KeyState(val metric: BaselineMetric) {
    val binCount: Int = metric.binning.binCount
    private val slotCount = binCount * WEEKS
    val weeks: LongArray = LongArray(slotCount) { EMPTY_WEEK }
    val counts: LongArray = LongArray(slotCount)
    val exposures: LongArray = LongArray(slotCount)
    val ewma: DoubleArray = DoubleArray(binCount) { Double.NaN }
    val ewmaWeeks: LongArray = LongArray(binCount) { EMPTY_WEEK }
    val restored: BooleanArray = BooleanArray(binCount)

    /**
     * True for a bin whose saved row (if any) is merged into memory, or known to not exist. A key
     * made by a sample (new, or back after an eviction) starts with every bin unchecked. The store
     * merges the saved row of an unchecked bin before it writes that bin, so a key that comes back
     * never replaces its saved history.
     */
    val checked: BooleanArray = BooleanArray(binCount)
    val dirty: BooleanArray = BooleanArray(binCount)

    /** True when at least one bin changed since the last save. */
    fun isDirty(): Boolean = dirty.any { it }

    /** Returns the slot index of [week] in [bin]. */
    fun slotIndex(bin: Int, week: Long): Int = bin * WEEKS + Math.floorMod(week, WEEKS.toLong()).toInt()

    /**
     * Adds [countDelta] and [exposureDelta] to the slot of [week] in [bin]. A slot that holds an
     * other week is folded into the drift average and reset first. Returns the number of
     * additions that saturated at [Long.MAX_VALUE].
     */
    fun add(bin: Int, week: Long, countDelta: Long, exposureDelta: Long, currentWeek: Long, config: BaselineConfig): Int {
        val index = slotIndex(bin, week)
        if (weeks[index] != week) {
            foldDrift(bin, week, currentWeek, config)
            weeks[index] = week
            counts[index] = 0L
            exposures[index] = 0L
        }
        // Both stored values and both deltas are never negative, so only the top can overflow.
        var saturated = 0
        if (countDelta > Long.MAX_VALUE - counts[index]) saturated++
        counts[index] = saturatingAdd(counts[index], countDelta)
        if (exposureDelta > Long.MAX_VALUE - exposures[index]) saturated++
        exposures[index] = saturatingAdd(exposures[index], exposureDelta)
        dirty[bin] = true
        return saturated
    }

    /**
     * Returns the value of one slot: a rate per metric unit, or a proportion for a ratio metric.
     * Returns NaN when the slot does not hold enough data.
     */
    fun slotValue(index: Int, config: BaselineConfig): Double {
        val count = counts[index]
        val exposure = exposures[index]
        return when (metric.kind) {
            MetricKind.RATIO -> {
                if (exposure < config.minTrials) {
                    Double.NaN
                } else {
                    // Saturation can in theory leave successes above trials. Clamp to 1.
                    min(count, exposure).toDouble() / exposure.toDouble()
                }
            }
            MetricKind.COUNT, MetricKind.AMOUNT -> {
                val period = metric.binning.periodMs
                // A repeated local hour at a DST change holds two real hours, so allow up to two
                // periods. More than that means overlapping exposure reports: cap it.
                val effective = min(exposure, period * MAX_PERIODS_PER_BIN)
                if (effective.toDouble() < config.minCoverage * period.toDouble()) {
                    Double.NaN
                } else {
                    count.toDouble() / (effective.toDouble() / metric.unitMs.toDouble())
                }
            }
        }
    }

    /**
     * Returns the usable slot values of [bin] for weeks [fromWeek] to [toWeek], without the slot of
     * [excludeWeek].
     */
    fun binValues(bin: Int, fromWeek: Long, toWeek: Long, excludeWeek: Long?, config: BaselineConfig): DoubleArray {
        val out = ArrayList<Double>(WEEKS)
        for (j in 0 until WEEKS) {
            val index = bin * WEEKS + j
            val week = weeks[index]
            if (week == EMPTY_WEEK || week < fromWeek || week > toWeek || week == excludeWeek) continue
            val value = slotValue(index, config)
            if (value.isFinite()) out.add(value)
        }
        return out.toDoubleArray()
    }

    /** Returns the distinct days with data in the weeks [fromWeek] to [toWeek], 0 to 28. */
    fun daysOfData(fromWeek: Long, toWeek: Long): Int = when (metric.binning) {
        MetricBinning.WEEKDAY_HOUR -> {
            val days = HashSet<Long>()
            for (index in weeks.indices) {
                val week = weeks[index]
                if (week == EMPTY_WEEK || week < fromWeek || week > toWeek || exposures[index] <= 0L) continue
                val bin = index / WEEKS
                days.add(week * BinCalendar.DAYS_PER_WEEK + bin / BinCalendar.HOURS_PER_DAY)
            }
            days.size
        }
        MetricBinning.WEEK -> {
            var totalDays = 0L
            for (index in weeks.indices) {
                val week = weeks[index]
                if (week == EMPTY_WEEK || week < fromWeek || week > toWeek) continue
                val exposure = min(exposures[index], BinCalendar.WEEK_MS)
                totalDays += exposure / BinCalendar.DAY_MS
            }
            min(totalDays, (WEEKS * BinCalendar.DAYS_PER_WEEK).toLong()).toInt()
        }
    }

    /**
     * Folds the median of the past weeks of [bin] into its drift average before the slot for
     * [newWeek] is reset. The weight of the new median is 1 − (1 − α)^days, so a gap of several
     * weeks weighs as many days.
     */
    private fun foldDrift(bin: Int, newWeek: Long, currentWeek: Long, config: BaselineConfig) {
        val lastWeek = ewmaWeeks[bin]
        // A fold week after the current week came from a wrong clock: it must not block folds.
        val lastIsFuture = lastWeek != EMPTY_WEEK && lastWeek > currentWeek
        if (lastWeek != EMPTY_WEEK && !lastIsFuture && newWeek <= lastWeek) return
        val past = binValues(bin, newWeek - WEEKS, newWeek - 1, null, config)
        if (past.size < config.minSlots) return
        val median = RobustStats.median(past)
        if (!median.isFinite()) return
        val current = ewma[bin]
        if (current.isNaN() || lastWeek == EMPTY_WEEK) {
            ewma[bin] = median
        } else {
            val weeksGap = if (lastIsFuture) 1L else min(newWeek - lastWeek, MAX_DRIFT_GAP_WEEKS)
            val days = (weeksGap * BinCalendar.DAYS_PER_WEEK).toDouble()
            val alpha = 1.0 - (1.0 - config.ewmaAlphaPerDay).pow(days)
            val next = current + alpha * (median - current)
            // Keep the old value if the update is not finite; never store NaN or infinity.
            if (next.isFinite()) ewma[bin] = next
        }
        ewmaWeeks[bin] = newWeek
    }

    /** Returns true when no slot of [bin] holds a week and the drift average is empty. */
    fun isBinEmpty(bin: Int): Boolean {
        for (j in 0 until WEEKS) {
            if (weeks[bin * WEEKS + j] != EMPTY_WEEK) return false
        }
        return ewma[bin].isNaN()
    }

    companion object {
        const val WEEKS: Int = BaselineStats.WEEKS_KEPT
        const val EMPTY_WEEK: Long = Long.MIN_VALUE
        const val MAX_PERIODS_PER_BIN: Long = 2L
        const val MAX_DRIFT_GAP_WEEKS: Long = 520L

        fun saturatingAdd(a: Long, b: Long): Long {
            val sum = a + b
            // Overflow happens only when both inputs have the same sign and the sum has the other.
            if (((a xor sum) and (b xor sum)) < 0L) return if (a < 0L) Long.MIN_VALUE else Long.MAX_VALUE
            return sum
        }
    }
}
