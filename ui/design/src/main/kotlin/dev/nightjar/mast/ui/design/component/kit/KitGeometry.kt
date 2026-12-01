package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjShapes

/*
 * Pure layout rules of the kit primitives. They have no Compose runtime state, so plain unit tests
 * check them without a device.
 */

/** Font scale at and above which two-column kit layouts reflow to one column. */
internal const val LARGE_FONT_SCALE: Float = 1.5f

/** True when the font scale is large enough that side-by-side kit layouts must stack. */
internal fun isLargeFont(fontScale: Float): Boolean = fontScale >= LARGE_FONT_SCALE

/** Highest unread count the nav badge shows as a number. Larger counts show the overflow label. */
internal const val BADGE_MAX: Int = 99

/**
 * Text of the nav badge for [count] unread items. Null means no badge.
 * Counts above [BADGE_MAX] show [overflowLabel] (for example "99+").
 */
internal fun badgeText(count: Int, overflowLabel: String): String? = when {
    count <= 0 -> null
    count > BADGE_MAX -> overflowLabel
    else -> count.toString()
}

/**
 * Shape of item [index] in a grouped list of [count] items: 24 dp outer corners on the first and
 * last item, 6 dp inner corners between items, and full 24 dp corners on a single item.
 */
internal fun groupedShape(index: Int, count: Int, shapes: NjShapes): RoundedCornerShape {
    require(count > 0) { "A grouped list needs at least one item." }
    require(index in 0 until count) { "Item index $index is outside 0 until $count." }
    return when {
        count == 1 -> shapes.groupedSingle
        index == 0 -> shapes.groupedFirst
        index == count - 1 -> shapes.groupedLast
        else -> shapes.groupedMiddle
    }
}

/**
 * Start x, in pixels from the left edge, of segment [index] of [count] equal segments across
 * [width] pixels. In right-to-left layouts the first segment is at the right edge.
 */
internal fun segmentLeft(index: Int, count: Int, width: Float, direction: LayoutDirection): Float {
    require(count > 0) { "A segmented control needs at least one segment." }
    require(index in 0 until count) { "Segment index $index is outside 0 until $count." }
    val segmentWidth = width / count
    val slot = if (direction == LayoutDirection.Rtl) count - 1 - index else index
    return segmentWidth * slot
}

/** Thumb of the kit switch: centre x from the left edge of the 52 dp track, and diameter. */
internal data class SwitchThumb(val centerX: Dp, val diameter: Dp)

/* Kit switch geometry: 52 x 32 filled track, no outline. */
internal val SWITCH_TRACK_WIDTH: Dp = 52.dp
private val THUMB_OFF_CENTER: Dp = 16.dp
private val THUMB_ON_CENTER: Dp = 38.dp
private val THUMB_OFF_DIAMETER: Dp = 16.dp
private val THUMB_ON_DIAMETER: Dp = 24.dp

/**
 * Thumb geometry for an on-fraction between 0 (off) and 1 (on). The thumb grows from 16 dp to
 * 24 dp and moves toward the end edge, which is the left edge in right-to-left layouts.
 */
internal fun switchThumb(fraction: Float, direction: LayoutDirection): SwitchThumb {
    val f = fraction.coerceIn(0f, 1f)
    val center = THUMB_OFF_CENTER + (THUMB_ON_CENTER - THUMB_OFF_CENTER) * f
    val diameter = THUMB_OFF_DIAMETER + (THUMB_ON_DIAMETER - THUMB_OFF_DIAMETER) * f
    val x = if (direction == LayoutDirection.Rtl) SWITCH_TRACK_WIDTH - center else center
    return SwitchThumb(centerX = x, diameter = diameter)
}
