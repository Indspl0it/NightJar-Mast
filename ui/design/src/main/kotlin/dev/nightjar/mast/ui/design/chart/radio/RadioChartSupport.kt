package dev.nightjar.mast.ui.design.chart.radio

import android.content.res.Resources
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/** Length of the one-shot draw-in of a radio chart. The kit limit for a chart draw-in is 900 ms. */
internal const val DRAW_IN_MILLIS: Int = 900

/** Unicode minus sign. The design screens write "−92 dBm" with it, not with a hyphen. */
internal const val MINUS_SIGN: Char = '−'

/**
 * Draw-in progress from 0 to 1 for one chart instance.
 *
 * With [animate] false (screenshots and the reduced-motion setting) the progress is 1 at once. The chart
 * animates once, when it first shows. Later data updates do not start the draw-in again, so a live chart
 * does not flash. Read the value inside a draw block, so that only drawing runs on each frame.
 */
@Composable
internal fun rememberDrawIn(animate: Boolean): Animatable<Float, AnimationVector1D> {
    val progress = remember { Animatable(if (animate) 0f else 1f) }
    LaunchedEffect(animate) {
        if (animate) {
            progress.animateTo(1f, tween(DRAW_IN_MILLIS, easing = FastOutSlowInEasing))
        } else {
            progress.snapTo(1f)
        }
    }
    return progress
}

/** First locale of these resources, the locale that summary sentences and labels use. */
internal fun Resources.chartLocale(): Locale {
    val locales = configuration.locales
    return if (locales.isEmpty) Locale.getDefault() else locales[0]
}

/** Local clock time "14:02" of [epochMillis] in [zone]. */
internal fun clockLabel(epochMillis: Long, zone: ZoneId, locale: Locale): String =
    DateTimeFormatter.ofPattern("HH:mm", locale).format(Instant.ofEpochMilli(epochMillis).atZone(zone))

/**
 * [value] as text in [locale] with at most [fractionDigits] decimals, and the Unicode minus sign for a
 * negative value. A value that rounds to zero has no sign.
 */
internal fun signedNumber(value: Double, fractionDigits: Int, locale: Locale): String {
    require(fractionDigits >= 0) { "Fraction digits must not be negative" }
    require(value.isFinite()) { "A shown value must be finite" }
    val format = NumberFormat.getNumberInstance(locale).apply {
        maximumFractionDigits = fractionDigits
        minimumFractionDigits = 0
        isGroupingUsed = true
    }
    val magnitude = format.format(abs(value))
    // Do not write "−0" for a small negative value that rounds to zero.
    val roundsToZero = format.format(0.0) == magnitude
    return if (value < 0 && !roundsToZero) "$MINUS_SIGN$magnitude" else magnitude
}

/** Whole number [value] as text in [locale], with the Unicode minus sign when negative. */
internal fun signedInt(value: Int, locale: Locale): String = signedNumber(value.toDouble(), 0, locale)

/**
 * Generation rank of a network type: 5G is 4, 2G is 1. A drop to a lower rank is a downgrade.
 */
internal val ChartNetworkType.rank: Int
    get() = when (this) {
        ChartNetworkType.FiveG -> 4
        ChartNetworkType.FourG -> 3
        ChartNetworkType.ThreeG -> 2
        ChartNetworkType.TwoG -> 1
    }
