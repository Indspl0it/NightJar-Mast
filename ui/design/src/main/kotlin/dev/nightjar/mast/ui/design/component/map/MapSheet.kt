package dev.nightjar.mast.ui.design.component.map

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** The three heights of the map sheet. */
enum class MapSheetHeight {
    /** A summary strip of about 110 dp. */
    Peek,

    /** Half of the available height. */
    Half,

    /** The full available height, under the status bar. */
    Full,
}

/** Height of the peek strip. */
val MAP_SHEET_PEEK: Dp = 110.dp

/** How far, in dp, a drag must go before the sheet moves to the next height. */
internal const val SNAP_DRAG_DP: Float = 48f

/** Fraction of the available height of the half detent. */
internal const val HALF_FRACTION: Float = 0.5f

/** The height in dp of [height] inside [available] dp. [Peek] never exceeds [available]. */
internal fun mapSheetDp(height: MapSheetHeight, available: Float): Float = when (height) {
    MapSheetHeight.Peek -> MAP_SHEET_PEEK.value.coerceAtMost(available)
    MapSheetHeight.Half -> (available * HALF_FRACTION).coerceAtLeast(MAP_SHEET_PEEK.value.coerceAtMost(available))
    MapSheetHeight.Full -> available
}

/**
 * The height after a drag of [dragDp] (negative is up) from [from]. A drag shorter than the snap
 * distance keeps the height. A longer drag moves one step, or two for a drag longer than twice the
 * distance, but never past [MapSheetHeight.Peek] or [MapSheetHeight.Full].
 */
internal fun snapAfterDrag(from: MapSheetHeight, dragDp: Float): MapSheetHeight {
    val order = MapSheetHeight.entries
    val steps = (kotlin.math.abs(dragDp) / SNAP_DRAG_DP).toInt().coerceAtMost(order.size - 1)
    val direction = if (dragDp < 0) 1 else -1
    return order[(from.ordinal + direction * steps).coerceIn(0, order.lastIndex)]
}

/**
 * Scaffold for the Map tab: the [map] fills the area and a sheet rises from the bottom at one of three
 * heights ([MapSheetHeight]). The caller holds the [height] and gets [onHeightChange] when the user
 * drags the handle to a new height. The sheet is `surface1` with 28 dp top corners and a 36 dp handle,
 * and its content is whatever [sheet] draws (a summary strip, the peek card, the list). While the user
 * drags, the sheet follows the finger; on release it snaps to the nearest detent in the drag direction.
 */
@Composable
fun MapSheetScaffold(
    height: MapSheetHeight,
    onHeightChange: (MapSheetHeight) -> Unit,
    modifier: Modifier = Modifier,
    map: @Composable () -> Unit,
    sheet: @Composable ColumnScope.() -> Unit,
) {
    val colors = NjMastTheme.colors
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val available = maxHeight.value
        var dragDp by remember { mutableFloatStateOf(0f) }
        val target = mapSheetDp(height, available)
        val live = (target + dragDp).coerceIn(mapSheetDp(MapSheetHeight.Peek, available), available)
        val animated by animateDpAsState(targetValue = live.dp, label = "MapSheetHeight")
        val shownHeight = if (dragDp != 0f) live.dp else animated
        val density = LocalDensity.current
        val currentHeight by rememberUpdatedState(height)
        val currentChange by rememberUpdatedState(onHeightChange)
        val finishDrag = {
            val moved = dragDp
            dragDp = 0f
            val next = snapAfterDrag(currentHeight, -moved)
            if (next != currentHeight) currentChange(next)
        }
        // A list in the sheet scrolls first. A drag up while the sheet is not full raises the sheet before the
        // list scrolls; a drag down that the list cannot use (it is at its top) lowers the sheet.
        val nested = remember(density.density, available) {
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    if (source != NestedScrollSource.UserInput || available.y >= 0f) return Offset.Zero
                    val room = available() - mapSheetDp(currentHeight, available()) - dragDp
                    if (room <= 0f) return Offset.Zero
                    dragDp -= available.y / density.density
                    return Offset(0f, available.y)
                }

                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    if (source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
                    dragDp -= available.y / density.density
                    return Offset(0f, available.y)
                }

                override suspend fun onPreFling(available: Velocity): Velocity {
                    if (dragDp != 0f) finishDrag()
                    return Velocity.Zero
                }

                private fun available(): Float = this@BoxWithConstraints.maxHeight.value
            }
        }
        Box(modifier = Modifier.fillMaxSize()) { map() }
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(shownHeight)
                .background(colors.surface1, NjMastTheme.shapes.sheet)
                .nestedScroll(nested)
                // The whole sheet owns vertical drags, so the map under it never pans from a touch on the sheet.
                // A scrolling list inside takes the drag first; the sheet gets what the list leaves.
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragEnd = { finishDrag() },
                        onDragCancel = { dragDp = 0f },
                    ) { change, delta ->
                        change.consume()
                        dragDp -= delta / density.density
                    }
                },
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(NjMastTheme.sizes.sheetHandle)
                        .background(colors.text4, NjMastTheme.shapes.pill),
                )
            }
            sheet()
        }
    }
}
