package dev.nightjar.mast.recorder.rollup

import dev.nightjar.mast.recorder.health.ModemRate

/**
 * Computes minute rollups from raw rows. Pure functions: the same rows and window always give the
 * same rollups, so a window can be rolled up again with no change.
 *
 * Time-weighted values: a sample is a step. It holds from its own time until the next sample of
 * its SIM, or until the end of the window when no later sample exists. The phone writes a sample
 * only when the cell or the signal changes, so a quiet minute has no sample of its own and still
 * gets the held values. Network-type time, cell time and the signal statistics all weigh a value by
 * the time it held. The held time is split at minute starts, so a sample near the end of a minute
 * also counts in the next minute. The last sample before the window starts is the first step of the
 * window.
 */
object MinuteRollups {
    /** One minute in milliseconds. */
    const val MINUTE_MS: Long = 60_000L

    /** The key for a network type that is not a short lower-case word. */
    const val OTHER_NET_TYPE: String = "other"

    private const val MS_PER_SECOND = 1_000L
    private const val SECONDS_PER_MINUTE = 60
    private val NET_TYPE_KEY = Regex("^[a-z0-9_]{1,16}$")

    /** The start of the minute that holds [ms]. */
    fun minuteOf(ms: Long): Long = Math.floorDiv(ms, MINUTE_MS) * MINUTE_MS

    /**
     * The cell rollups of every minute in `[fromMs, toMs)` that holds a sample or covered time,
     * ordered by SIM and minute.
     *
     * @param samples the samples of every SIM that are older than [toMs]. Of the samples before
     *   [fromMs] only the last one of each SIM counts: it holds into the window. Samples at or after
     *   [toMs] are ignored.
     */
    fun cellRollups(samples: List<RollupSample>, fromMs: Long, toMs: Long): List<CellMinuteRollup> {
        requireWindow(fromMs, toMs)
        val out = mutableListOf<CellMinuteRollup>()
        val bySim = samples.asSequence()
            .filter { it.tsMs < toMs }
            .groupBy { it.sim }
        for (sim in bySim.keys.sorted()) {
            val sortedAll = bySim.getValue(sim).sortedBy { it.tsMs }
            val firstInWindow = sortedAll.indexOfFirst { it.tsMs >= fromMs }
            val carryIn = (if (firstInWindow < 0) sortedAll.size else firstInWindow) - 1
            val sorted = if (carryIn > 0) sortedAll.subList(carryIn, sortedAll.size) else sortedAll
            val minutes = sortedMapOf<Long, MinuteAccumulator>()
            sorted.forEachIndexed { index, sample ->
                val key = netTypeKey(sample.netType)
                val next = sorted.getOrNull(index + 1)?.tsMs ?: toMs
                val coverEnd = minOf(next, toMs)
                var start = maxOf(sample.tsMs, fromMs)
                while (start < coverEnd) {
                    val minute = minuteOf(start)
                    val end = minOf(coverEnd, saturatingAdd(minute, MINUTE_MS))
                    minutes.getOrPut(minute) { MinuteAccumulator() }.cover(key, sample, end - start)
                    start = end
                }
                if (sample.tsMs >= fromMs) {
                    minutes.getOrPut(minuteOf(sample.tsMs)) { MinuteAccumulator() }.add(key)
                }
            }
            for ((minute, acc) in minutes) out += acc.toRollup(sim, minute)
        }
        return out
    }

    /**
     * The rate rollups of `[fromMs, toMs)`: the counts and sizes of each message class and SIM,
     * summed per minute, ordered by minute, SIM and class. Negative counts or sizes count as 0.
     */
    fun rateRollups(rates: List<ModemRate>, fromMs: Long, toMs: Long): List<RateMinuteRollup> {
        requireWindow(fromMs, toMs)
        val sums = sortedMapOf<RateKey, LongArray>(compareBy<RateKey>({ it.minuteMs }, { it.sim }, { it.msgClass }))
        for (rate in rates) {
            if (rate.tsMs < fromMs || rate.tsMs >= toMs) continue
            val sum = sums.getOrPut(RateKey(minuteOf(rate.tsMs), rate.sim, rate.msgClass)) { LongArray(2) }
            sum[0] = saturatingAdd(sum[0], rate.count.toLong().coerceAtLeast(0))
            sum[1] = saturatingAdd(sum[1], rate.bytes.coerceAtLeast(0))
        }
        return sums.map { (key, sum) ->
            val count = sum[0].coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            RateMinuteRollup(key.minuteMs, key.sim, key.msgClass, count, sum[1])
        }
    }

    /** [netType] when it is a short lower-case word, else [OTHER_NET_TYPE]. */
    fun netTypeKey(netType: String): String = if (NET_TYPE_KEY.matches(netType)) netType else OTHER_NET_TYPE

    private fun requireWindow(fromMs: Long, toMs: Long) {
        require(fromMs < toMs) { "A rollup window must end after it starts" }
        require(fromMs == minuteOf(fromMs) && toMs == minuteOf(toMs)) { "A rollup window starts and ends at a minute" }
    }

    internal fun saturatingAdd(a: Long, b: Long): Long {
        val sum = a + b
        // Overflow happens only when both have the same sign and the sum has the other sign.
        return if ((a xor sum) and (b xor sum) < 0) (if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE) else sum
    }

    private data class RateKey(val minuteMs: Long, val sim: Int, val msgClass: String)

    /** The running values of one SIM and minute. */
    private class MinuteAccumulator {
        val netTypeMs = mutableMapOf<String, Long>()
        val cellMs = mutableMapOf<String, Long>()
        val netTypeCount = mutableMapOf<String, Int>()
        val rsrp = StatsAccumulator()
        val rsrq = StatsAccumulator()
        val sinr = StatsAccumulator()
        var taMin: Int? = null
        var taMax: Int? = null
        var count = 0

        /** The values of [sample] held for [ms] of this minute. */
        fun cover(netType: String, sample: RollupSample, ms: Long) {
            netTypeMs[netType] = (netTypeMs[netType] ?: 0L) + ms
            sample.cellKey?.let { cellMs[it] = (cellMs[it] ?: 0L) + ms }
            rsrp.add(sample.rsrp, ms)
            rsrq.add(sample.rsrq, ms)
            sinr.add(sample.sinr, ms)
            sample.ta?.let { ta ->
                taMin = minOf(taMin ?: ta, ta)
                taMax = maxOf(taMax ?: ta, ta)
            }
        }

        /** Counts [sample], which was taken in this minute. */
        fun add(netType: String) {
            count++
            netTypeCount[netType] = (netTypeCount[netType] ?: 0) + 1
        }

        fun toRollup(sim: Int, minute: Long): CellMinuteRollup {
            val seconds = seconds()
            val netType = longest(netTypeMs) ?: netTypeCount.entries.longestBy { it.value.toLong() }
            return CellMinuteRollup(
                sim = sim,
                minuteMs = minute,
                cellKey = longest(cellMs),
                netType = netType,
                netTypeSeconds = seconds,
                rsrp = rsrp.stats(),
                rsrq = rsrq.stats(),
                sinr = sinr.stats(),
                taMin = taMin,
                taMax = taMax,
                sampleCount = count,
            )
        }

        /**
         * Whole seconds per network type, rounded to the nearest second. Rounding can make the sum
         * 61; the largest entries give back the extra seconds, so the sum is never above 60.
         */
        private fun seconds(): Map<String, Int> {
            val rounded = netTypeMs.mapValues { (_, ms) ->
                ((ms + MS_PER_SECOND / 2) / MS_PER_SECOND).coerceIn(0L, SECONDS_PER_MINUTE.toLong()).toInt()
            }.toMutableMap()
            var extra = rounded.values.sum() - SECONDS_PER_MINUTE
            while (extra > 0) {
                val key = rounded.entries.longestBy { it.value.toLong() } ?: break
                rounded[key] = (rounded.getValue(key) - 1).coerceAtLeast(0)
                extra--
            }
            return rounded.filterValues { it > 0 }.toSortedMap()
        }

        /** The key with the largest time; on a tie, the first key in text order. */
        private fun longest(times: Map<String, Long>): String? = times.entries.longestBy { it.value }

        private fun <V> Iterable<Map.Entry<String, V>>.longestBy(value: (Map.Entry<String, V>) -> Long): String? =
            sortedBy { it.key }.maxByOrNull(value)?.key
    }

    /** Smallest and largest value of one measure, and its mean weighted by the time each value held. */
    private class StatsAccumulator {
        private var min = Double.POSITIVE_INFINITY
        private var max = Double.NEGATIVE_INFINITY
        private var weightedSum = 0.0
        private var weightMs = 0L

        /** Adds [value] held for [ms]. A missing or broken value is left out. */
        fun add(value: Double?, ms: Long) {
            if (value == null || !value.isFinite()) return
            min = minOf(min, value)
            max = maxOf(max, value)
            weightedSum += value * ms
            weightMs += ms
        }

        fun stats(): MinuteStats? = if (weightMs <= 0L) null else MinuteStats(min, weightedSum / weightMs, max)
    }
}
