package dev.nightjar.mast.research.home

import dev.nightjar.mast.ui.design.chart.core.MessageRateData
import kotlin.math.roundToInt

/**
 * Modem message counts over a time window, one total per bin, for the Research home chart.
 *
 * @property totals Messages per bin, sent plus received. A bin that was not counted is null: it is
 *   unknown, never zero.
 * @property binSeconds The length of one bin.
 * @property startMs The wall-clock start of the first bin, or null when the clock is not known.
 */
data class RateSeries(
    val totals: List<Int?>,
    val binSeconds: Int,
    val startMs: Long? = null,
) {
    /** The newest known bin as messages per second, or null when no bin is known. */
    val nowPerSecond: Int? get() = totals.lastOrNull { it != null }?.let(::perSecond)

    /** The mean of the known bins as messages per second, or null when no bin is known. */
    val averagePerSecond: Int?
        get() {
            val known = totals.filterNotNull()
            if (known.isEmpty()) return null
            return perSecond(known.sumOf { it.toLong() }.toDouble() / known.size)
        }

    /** The largest known bin as messages per second, or null when no bin is known. */
    val peakPerSecond: Int? get() = totals.filterNotNull().maxOrNull()?.let(::perSecond)

    /** True when at least one bin is known. */
    val hasData: Boolean get() = totals.any { it != null }

    private fun perSecond(count: Int): Int = perSecond(count.toDouble())

    private fun perSecond(count: Double): Int = (count / binSeconds.coerceAtLeast(1)).roundToInt()

    companion object {
        /**
         * The series of [data]. A source without direction gives its total in `sent`. A bin with a
         * missing direction is unknown, because half a count would read as a lower rate.
         */
        fun of(data: MessageRateData, startMs: Long?): RateSeries = RateSeries(
            totals = data.bins.map { bin ->
                val sent = bin.sent
                val received = bin.received
                when {
                    data.total -> sent
                    sent == null || received == null -> null
                    else -> (sent.toLong() + received.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
            },
            binSeconds = data.binSeconds,
            startMs = startMs,
        )
    }
}
