package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.runtime.Immutable
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Maps a continuous data domain onto a pixel range.
 *
 * The range can run in either direction. A y axis usually maps the domain minimum to the bottom pixel,
 * so `rangeStart` is larger than `rangeEnd` there.
 *
 * A domain with zero span maps every value to the middle of the range.
 */
@Immutable
class LinearScale(
    /** Data value that maps to [rangeStart]. */
    val domainStart: Double,
    /** Data value that maps to [rangeEnd]. */
    val domainEnd: Double,
    /** Pixel position of [domainStart]. */
    val rangeStart: Float,
    /** Pixel position of [domainEnd]. */
    val rangeEnd: Float,
) {
    init {
        require(domainStart.isFinite() && domainEnd.isFinite()) { "Scale domain must be finite" }
        require(rangeStart.isFinite() && rangeEnd.isFinite()) { "Scale range must be finite" }
    }

    private val domainSpan: Double = domainEnd - domainStart
    private val rangeSpan: Float = rangeEnd - rangeStart

    /** Pixel position of [value]. Values outside the domain map outside the range. */
    fun map(value: Double): Float {
        if (domainSpan == 0.0) return rangeStart + rangeSpan / 2f
        val t = (value - domainStart) / domainSpan
        return (rangeStart + t * rangeSpan).toFloat()
    }

    /** Pixel position of [value], with [value] first held inside the domain. */
    fun mapClamped(value: Double): Float =
        map(value.coerceIn(min(domainStart, domainEnd), max(domainStart, domainEnd)))

    /** Data value at pixel [position]. A zero-width range returns [domainStart]. */
    fun invert(position: Float): Double {
        if (rangeSpan == 0f) return domainStart
        val t = (position - rangeStart).toDouble() / rangeSpan
        return domainStart + t * domainSpan
    }

    /** About [target] round tick values inside the domain, in ascending order. */
    fun ticks(target: Int = DEFAULT_TICK_COUNT): List<Double> = niceTicks(domainStart, domainEnd, target)

    private companion object {
        const val DEFAULT_TICK_COUNT = 5
    }
}

/**
 * Maps a time window, in epoch milliseconds, onto a pixel range.
 *
 * Time charts use it for the x axis. An empty window maps every instant to the middle of the range.
 */
@Immutable
class TimeScale(
    /** First instant of the window, epoch milliseconds. */
    val startMillis: Long,
    /** Last instant of the window, epoch milliseconds. */
    val endMillis: Long,
    /** Pixel position of [startMillis]. */
    val rangeStart: Float,
    /** Pixel position of [endMillis]. */
    val rangeEnd: Float,
) {
    init {
        require(endMillis >= startMillis) { "Time window must not end before it starts" }
        require(rangeStart.isFinite() && rangeEnd.isFinite()) { "Scale range must be finite" }
    }

    private val windowMillis: Long = endMillis - startMillis
    private val rangeSpan: Float = rangeEnd - rangeStart

    /** Pixel position of the instant [epochMillis]. Instants outside the window map outside the range. */
    fun map(epochMillis: Long): Float {
        if (windowMillis == 0L) return rangeStart + rangeSpan / 2f
        val t = (epochMillis - startMillis).toDouble() / windowMillis
        return (rangeStart + t * rangeSpan).toFloat()
    }

    /** Pixel position of [epochMillis], with the instant first held inside the window. */
    fun mapClamped(epochMillis: Long): Float = map(epochMillis.coerceIn(startMillis, endMillis))

    /** Instant at pixel [position], rounded to the nearest millisecond. */
    fun invert(position: Float): Long {
        if (rangeSpan == 0f) return startMillis
        val t = (position - rangeStart).toDouble() / rangeSpan
        return startMillis + (t * windowMillis).roundToLong()
    }

    /** Pixel width of the span from [fromMillis] to [toMillis]. Never negative. */
    fun width(fromMillis: Long, toMillis: Long): Float = abs(map(toMillis) - map(fromMillis))
}

/**
 * Splits a pixel range into equal bands, one per category: SIM lanes, ladder rows, day columns, bars.
 *
 * Padding values are fractions of one step. [paddingInner] is the gap between bands, [paddingOuter] the
 * gap before the first band and after the last band.
 */
@Immutable
class BandScale(
    /** Number of bands. Zero gives an empty scale. */
    val count: Int,
    /** Pixel position where the first band area starts. */
    val rangeStart: Float,
    /** Pixel position where the last band area ends. */
    val rangeEnd: Float,
    /** Gap between bands as a fraction of one step, from 0 inclusive to 1 exclusive. */
    val paddingInner: Float = 0f,
    /** Gap at each end as a fraction of one step. Not negative. */
    val paddingOuter: Float = 0f,
) {
    init {
        require(count >= 0) { "Band count must not be negative" }
        require(paddingInner >= 0f && paddingInner < 1f) { "Inner padding must be in [0, 1)" }
        require(paddingOuter >= 0f) { "Outer padding must not be negative" }
    }

    /** Distance from the start of one band to the start of the next band. */
    val step: Float =
        if (count == 0) 0f else (rangeEnd - rangeStart) / (count - paddingInner + 2f * paddingOuter)

    /** Width of one band. */
    val bandwidth: Float = step * (1f - paddingInner)

    /** Pixel position where band [index] starts. */
    fun start(index: Int): Float {
        require(index in 0 until count) { "Band index $index is outside 0 until $count" }
        return rangeStart + paddingOuter * step + index * step
    }

    /** Pixel position of the centre of band [index]. */
    fun center(index: Int): Float = start(index) + bandwidth / 2f
}

/** Error thresholds that pick a 10, 5, 2 or 1 multiple for a tick step. */
private val E10 = sqrt(50.0)
private val E5 = sqrt(10.0)
private val E2 = sqrt(2.0)

/**
 * Tolerance, in tick steps, for the first and last tick index. Floating-point error can put a domain
 * end that is on a tick just past it, for example 0.1 + 0.2 = 0.30000000000000004. Without this
 * tolerance the end tick would be lost.
 */
private const val TICK_EPSILON = 1e-9

/** Upper bound on the number of ticks one call returns, so a bad target cannot exhaust memory. */
private const val MAX_TICKS = 1_000

/**
 * Round tick values between [start] and [end], about [target] of them, in ascending order.
 *
 * The step is 1, 2 or 5 times a power of ten. Values are exact decimal multiples of the step, so a
 * step of 0.1 gives 0.3 and not 0.30000000000000004. A domain end that is within floating-point
 * error of a tick keeps that tick. An empty domain returns that one value.
 */
fun niceTicks(start: Double, end: Double, target: Int): List<Double> {
    require(start.isFinite() && end.isFinite()) { "Tick domain must be finite" }
    if (target <= 0) return emptyList()
    val lo = min(start, end)
    val hi = max(start, end)
    if (lo == hi) return listOf(lo)
    val step = niceStep(hi - lo, target)
    return if (step >= 1.0) {
        val first = ceil(lo / step - TICK_EPSILON).toLong()
        val last = floor(hi / step + TICK_EPSILON).toLong()
        (first..min(last, first + MAX_TICKS - 1)).map { it * step }
    } else {
        // Divide by the inverse step. This keeps values like 0.3 exact.
        val inverse = (1.0 / step).roundToLong().toDouble()
        val first = ceil(lo * inverse - TICK_EPSILON).toLong()
        val last = floor(hi * inverse + TICK_EPSILON).toLong()
        (first..min(last, first + MAX_TICKS - 1)).map { it / inverse }
    }
}

/** Tick step for a domain of width [span] that gives about [target] ticks. */
internal fun niceStep(span: Double, target: Int): Double {
    val raw = span / target
    val magnitude = 10.0.pow(floor(log10(raw)))
    val error = raw / magnitude
    val factor = when {
        error >= E10 -> 10.0
        error >= E5 -> 5.0
        error >= E2 -> 2.0
        else -> 1.0
    }
    return magnitude * factor
}
