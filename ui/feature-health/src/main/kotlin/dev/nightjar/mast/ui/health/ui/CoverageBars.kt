package dev.nightjar.mast.ui.health.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.health.R
import dev.nightjar.mast.ui.health.vm.CoverageDayUi
import dev.nightjar.mast.ui.health.vm.CoverageKind

/** What one day bar shows, in milliseconds. A day with no measured time has no bar. */
internal data class DayShare(val seenMs: Long, val blindMs: Long, val unknownMs: Long) {
    val totalMs: Long get() = seenMs + blindMs + unknownMs

    /**
     * The seen share of the measured time of the day, in whole percent rounded down, or null when no
     * time was measured. It is below 100 while any blind time exists.
     */
    val seenPercent: Int?
        get() {
            val measured = seenMs + blindMs
            if (measured <= 0L) return null
            val percent = (seenMs * PERCENT / measured).toInt()
            return if (blindMs > 0L) percent.coerceAtMost(PERCENT - 1) else percent
        }
}

/** The time shares of [day]. Time after now has no span, so it never counts. */
internal fun dayShare(day: CoverageDayUi): DayShare {
    var seen = 0L
    var blind = 0L
    var unknown = 0L
    for (span in day.spans) {
        val length = (span.endMs - span.startMs).coerceAtLeast(0L)
        when (span.kind) {
            CoverageKind.SEEN -> seen += length
            CoverageKind.BLIND -> blind += length
            CoverageKind.UNKNOWN -> unknown += length
        }
    }
    return DayShare(seen, blind, unknown)
}

/**
 * The seven day bars of the coverage block. A bar is as high as the day is long. The filled part is
 * the time that NightJar saw, the hatched part above it is the time that it did not see, and what is
 * left is time that nobody measured. The weekday and the seen percent sit under each bar. The
 * geometry is computed once for a data set and a size.
 */
@Composable
internal fun CoverageBars(days: List<CoverageDayUi>, modifier: Modifier = Modifier) {
    val spacing = NjMastTheme.spacing
    val shares = remember(days) { days.map(::dayShare) }
    val locale = LocalConfiguration.current.locales[0]
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(BAR_GAP),
    ) {
        days.forEachIndexed { index, day ->
            val share = shares[index]
            val today = index == days.lastIndex
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(spacing.xs),
            ) {
                DayBar(share = share, today = today)
                val weekday = day.date.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, locale)
                Text(
                    text = weekday,
                    style = NjMastTheme.type.chartAxis,
                    color = if (today) NjMastTheme.colors.text1 else NjMastTheme.colors.text3,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
                Text(
                    text = share.seenPercent?.toString() ?: stringResource(R.string.coverage_day_none),
                    style = NjMastTheme.type.chartAxis,
                    color = NjMastTheme.colors.text3,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun DayBar(share: DayShare, today: Boolean) {
    val colors = NjMastTheme.colors
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(BAR_HEIGHT)
            .clearAndSetSemantics {},
    ) {
        val corner = CornerRadius(BAR_CORNER.toPx())
        val width = size.width
        val height = size.height
        if (share.totalMs <= 0L) return@Canvas
        drawRoundRect(color = colors.surface2, size = Size(width, height), cornerRadius = corner)
        val seenH = height * share.seenMs / share.totalMs
        val blindH = if (share.blindMs > 0L) {
            (height * share.blindMs / share.totalMs).coerceAtLeast(MIN_BLIND.toPx())
        } else {
            0f
        }
        if (blindH > 0f) {
            // The hatch sits on top of the seen part, and never grows past the bar.
            val top = (height - seenH - blindH).coerceAtLeast(0f)
            val clip = Path().apply {
                addRoundRect(RoundRect(0f, top, width, top + blindH, corner))
            }
            clipPath(clip) {
                val step = HATCH_STEP.toPx()
                var x = -blindH
                while (x < width + blindH) {
                    drawLine(
                        color = colors.text4,
                        start = Offset(x, top + blindH),
                        end = Offset(x + blindH, top),
                        strokeWidth = HATCH_STROKE.toPx(),
                    )
                    x += step
                }
            }
        }
        if (seenH > 0f) {
            drawRoundRect(
                color = colors.text2.copy(alpha = if (today) 1f else PAST_ALPHA),
                topLeft = Offset(0f, height - seenH),
                size = Size(width, seenH),
                cornerRadius = corner,
            )
        }
    }
}

private val BAR_GAP = 12.dp
private val BAR_HEIGHT = 64.dp
private val BAR_CORNER = 3.dp
private val MIN_BLIND = 3.dp
private val HATCH_STEP = 4.dp
private val HATCH_STROKE = 1.4.dp
private const val PAST_ALPHA = 0.7f
private const val PERCENT = 100
