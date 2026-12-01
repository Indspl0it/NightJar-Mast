package dev.nightjar.mast.ui.design.component.map

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.icon.NjSymbolStyle
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * One button of the [MapToolbar]: layers, recenter and so on. [selected] marks a layer that is on.
 * A button with [enabled] false is dimmed and does nothing, for example zoom in at the highest zoom.
 */
@Immutable
data class MapToolbarItem(
    val icon: String,
    val contentDescription: String,
    val onClick: () -> Unit,
    val selected: Boolean = false,
    val enabled: Boolean = true,
)

private val TOOLBAR_BUTTON = 44.dp
private const val DISABLED_ALPHA = 0.38f

/**
 * Vertical floating toolbar over the map: a `surface2` rounded bar, 48 dp wide, with icon buttons 44 dp
 * high and 2 dp apart. A selected button has a `primaryContainer` fill and a filled `primary` icon. It has no
 * outline and no shadow. An empty list draws nothing.
 */
@Composable
fun MapToolbar(
    items: List<MapToolbarItem>,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val colors = NjMastTheme.colors
    Column(
        modifier = modifier
            .clip(NjMastTheme.shapes.card)
            .background(colors.surface2)
            .padding(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items.forEach { item ->
            Box(
                modifier = Modifier
                    .size(TOOLBAR_BUTTON)
                    .clip(NjMastTheme.shapes.pill)
                    .background(if (item.selected) colors.primaryContainer else colors.surface2)
                    .clickable(enabled = item.enabled, role = Role.Button, onClick = item.onClick)
                    .alpha(if (item.enabled) 1f else DISABLED_ALPHA)
                    .semantics {
                        contentDescription = item.contentDescription
                        selected = item.selected
                    },
                contentAlignment = Alignment.Center,
            ) {
                NjSymbol(
                    name = item.icon,
                    contentDescription = null,
                    color = if (item.selected) colors.primary else colors.text1,
                    size = 22.dp,
                    style = if (item.selected) NjSymbolStyle.Active else NjSymbolStyle.Regular,
                )
            }
        }
    }
}
