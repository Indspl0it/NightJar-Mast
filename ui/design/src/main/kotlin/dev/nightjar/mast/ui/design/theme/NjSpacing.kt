package dev.nightjar.mast.ui.design.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The NightJar Mast spacing scale, from the frozen design language. */
@Immutable
class NjSpacing internal constructor(
    /** 4 dp. */
    val xs: Dp,
    /** 8 dp. */
    val s: Dp,
    /** 12 dp. */
    val m: Dp,
    /** 16 dp. */
    val l: Dp,
    /** 24 dp. */
    val xl: Dp,
    /** Gap between the blocks of a screen: 20 dp. */
    val screenGap: Dp,
    /** Gap between the parts of a list row: 14 dp. */
    val rowGap: Dp,
    /** Left and right padding of a screen: 16 dp. */
    val screenSide: Dp,
    /** Gap between the items of a grouped list: 2 dp. */
    val groupedListGap: Dp,
    /** Gap between the segments of a connected button group: 2 dp. */
    val segmentGap: Dp,
    /** Gap between the two columns of the checks grid: 6 dp. */
    val checkGap: Dp,
)

/** The spacing scale. The light and dark themes share it. */
internal val njSpacing: NjSpacing = NjSpacing(
    xs = 4.dp,
    s = 8.dp,
    m = 12.dp,
    l = 16.dp,
    xl = 24.dp,
    screenGap = 20.dp,
    rowGap = 14.dp,
    screenSide = 16.dp,
    groupedListGap = 2.dp,
    segmentGap = 2.dp,
    checkGap = 6.dp,
)
