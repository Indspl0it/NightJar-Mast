package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * Kit grouped list (M3 segmented list, kit.css `.group`): items on `surface1` with 2 dp gaps, 26 dp
 * outer corners and 6 dp inner corners. [inSheet] uses `surface2`, as rows inside a sheet do
 * (kit.css `.sheet .group > .row`).
 *
 * An empty list draws nothing. The list has no card behind it. Do not put a grouped list inside [NjCard]: the kit has no
 * nested cards.
 */
@Composable
fun <T> NjGroupedList(
    items: List<T>,
    modifier: Modifier = Modifier,
    inSheet: Boolean = false,
    itemContent: @Composable (item: T) -> Unit,
) {
    if (items.isEmpty()) return
    val colors = NjMastTheme.colors
    val shapes = NjMastTheme.shapes
    val fill = if (inSheet) colors.surface2 else colors.surface1
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.groupedListGap),
    ) {
        items.forEachIndexed { index, item ->
            val shape = groupedShape(index, items.size, shapes)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(fill),
            ) {
                itemContent(item)
            }
        }
    }
}

/* Kit section header (kit.css .n-sec): 24 dp minimum, 4 dp side padding. */
/**
 * Section title with an optional accent link. Same as [NjSectionLabel] without an aside; kept for
 * callers that use the older name.
 */
@Composable
fun NjSection(
    title: String,
    modifier: Modifier = Modifier,
    linkLabel: String? = null,
    onLink: (() -> Unit)? = null,
) {
    NjSectionLabel(title = title, modifier = modifier, linkLabel = linkLabel, onLink = onLink)
}

private val CARD_PADDING = PaddingValues(start = 18.dp, top = 18.dp, end = 18.dp, bottom = 16.dp)
private val CARD_FLUSH_PADDING = PaddingValues(vertical = 4.dp)

/**
 * Kit card (kit.css `.card`): `surface1`, 26 dp corners, 18 dp padding (16 dp at the bottom).
 *
 * [raised] uses `surface2`. The kit uses it for warning and attack cards, but the card colour
 * never carries severity by itself. [flush] removes the side padding so rows reach the edges.
 */
@Composable
fun NjCard(
    modifier: Modifier = Modifier,
    raised: Boolean = false,
    flush: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = NjMastTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.card)
            .background(if (raised) colors.surface2 else colors.surface1)
            .padding(if (flush) CARD_FLUSH_PADDING else CARD_PADDING),
        content = content,
    )
}
