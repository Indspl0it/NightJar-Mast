package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.icon.NjSymbolStyle
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** How a [NjTile] reads. None of the states uses colour to say fault: the shape and weight say it. */
enum class NjTileState {
    /** Seen and in order. */
    Clear,

    /** Needs a look: shown first, with a filled icon, heavier text and a `surface3` fill. */
    Flagged,

    /** Not visible on this phone: dimmed, shown last. Never a fault. */
    Dimmed,
}

/** One list tile of [NjTileGrid]: an icon, a name and an optional second line. */
@Immutable
data class NjTile(
    val name: String,
    val icon: String,
    val state: NjTileState = NjTileState.Clear,
    val sub: String? = null,
    val onClick: (() -> Unit)? = null,
)

/**
 * The tiles in reading order: flagged first, then clear, then dimmed. The order inside each group
 * is the order of [tiles].
 */
internal fun orderedTiles(tiles: List<NjTile>): List<NjTile> =
    tiles.filter { it.state == NjTileState.Flagged } +
        tiles.filter { it.state == NjTileState.Clear } +
        tiles.filter { it.state == NjTileState.Dimmed }

private val TILE_ICON = 20.dp

/**
 * Grid of list tiles (the checks grid, the Timeline stats): [columns] equal columns with 6 dp gaps.
 * Each tile is 16 dp rounded and filled, with its icon and name on one centred line. The grid orders
 * the tiles itself: flagged first, dimmed last. A tile in a short last row leaves the other cells
 * empty. An empty list draws nothing.
 */
@Composable
fun NjTileGrid(
    tiles: List<NjTile>,
    modifier: Modifier = Modifier,
    columns: Int = 2,
) {
    if (tiles.isEmpty()) return
    val perRow = columns.coerceAtLeast(1)
    val gap = NjMastTheme.spacing.checkGap
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        orderedTiles(tiles).chunked(perRow).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                row.forEach { tile -> TileCell(tile, Modifier.weight(1f).fillMaxHeight()) }
                repeat(perRow - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun TileCell(tile: NjTile, modifier: Modifier) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val flagged = tile.state == NjTileState.Flagged
    val dimmed = tile.state == NjTileState.Dimmed
    val fill = if (flagged) colors.surface3 else colors.surface1
    val nameColor = if (dimmed) colors.text3 else colors.text1
    val iconColor = when (tile.state) {
        NjTileState.Flagged -> colors.text1
        NjTileState.Clear -> colors.text2
        NjTileState.Dimmed -> colors.text4
    }
    val click = if (tile.onClick != null) Modifier.clickable(role = Role.Button, onClick = tile.onClick) else Modifier
    Row(
        modifier = modifier
            .clip(NjMastTheme.shapes.listTile)
            .background(fill)
            .then(click)
            .semantics(mergeDescendants = true) {}
            .heightIn(min = NjMastTheme.sizes.checkTileMin)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        NjSymbol(
            name = tile.icon,
            contentDescription = null,
            color = iconColor,
            size = TILE_ICON,
            style = if (flagged) NjSymbolStyle.Active else NjSymbolStyle.Regular,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = tile.name,
                style = if (flagged) type.rowTitle else type.body,
                color = nameColor,
            )
            if (!tile.sub.isNullOrBlank()) {
                Text(text = tile.sub, style = type.sub, color = if (dimmed) colors.text4 else colors.text3)
            }
        }
    }
}
