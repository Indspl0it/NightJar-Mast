package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.icon.NjSymbolStyle
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** Number of destinations in the kit nav bar. */
const val NJ_NAV_BAR_ITEMS: Int = 5

/**
 * One nav bar destination. [icon] is a Material Symbols name from `NjSymbols.names`. The active
 * item draws it filled. [unread] above zero shows a badge and adds the count to the TalkBack label.
 */
@Immutable
data class NjNavItem(
    val label: String,
    val icon: String,
    val unread: Int = 0,
)

/* Kit badge geometry (kit.css .n-badge): 16 dp high, 38 dp from the pill start, 4 dp side padding. */
private val BADGE_HEIGHT = 16.dp
private val BADGE_START = 38.dp
private val BADGE_PADDING = 4.dp

/**
 * Kit bottom navigation (kit.css `.n-nav`): 80 dp high, five equal items, `navBg` (surface 1) with no top line. The active item has a 64 x 32 dp `primaryContainer` pill with the filled
 * glyph in `primary`. TalkBack reads "<label>, <n> unread" when an item has unread items.
 *
 * A [selectedIndex] outside the items selects no item, for screens that are not a tab. Unread
 * counts of zero or less show no badge. Counts above 99 show "99+", and TalkBack reads the count.
 */
@Composable
fun NjNavBar(
    items: List<NjNavItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    require(items.size == NJ_NAV_BAR_ITEMS) {
        "The nav bar has exactly $NJ_NAV_BAR_ITEMS items, not ${items.size}."
    }
    val colors = NjMastTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = NjMastTheme.sizes.navBar)
            .background(colors.navBg)
            .selectableGroup(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEachIndexed { index, item ->
            NjNavBarItem(
                item = item,
                selected = index == selectedIndex,
                onItemClick = { onSelect(index) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
internal fun NjNavBarItem(
    item: NjNavItem,
    selected: Boolean,
    onItemClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val pill = NjMastTheme.sizes.navPill
    val badge = badgeText(item.unread, stringResource(R.string.design_kit_badge_overflow))
    val description = if (item.unread > 0) {
        pluralStringResource(R.plurals.design_kit_nav_unread, item.unread, item.label, item.unread)
    } else {
        item.label
    }
    Column(
        modifier = modifier
            .heightIn(min = NjMastTheme.sizes.navBar)
            .selectable(selected = selected, role = Role.Tab, onClick = onItemClick)
            .clearAndSetSemantics {
                contentDescription = description
                this.selected = selected
                role = Role.Tab
                onClick {
                    onItemClick()
                    true
                }
            }
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Box(
            modifier = Modifier
                .size(pill)
                .background(
                    color = if (selected) colors.primaryContainer else colors.navBg,
                    shape = NjMastTheme.shapes.pill,
                ),
            contentAlignment = Alignment.Center,
        ) {
            NjSymbol(
                name = item.icon,
                contentDescription = null,
                // Kit `.tab`: inactive tabs are `text3`, the active icon is `primary` on the pill.
                color = if (selected) colors.primary else colors.text3,
                style = if (selected) NjSymbolStyle.Active else NjSymbolStyle.Regular,
            )
            if (badge != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .offset(x = BADGE_START)
                        .heightIn(min = BADGE_HEIGHT)
                        .widthIn(min = BADGE_HEIGHT)
                        .background(colors.primary, NjMastTheme.shapes.pill)
                        .padding(horizontal = BADGE_PADDING),
                    contentAlignment = Alignment.Center,
                ) {
                    // The kit badge is 11 sp bold. The nearest theme style is the 12 sp bold netType.
                    Text(text = badge, style = type.netType, color = colors.onPrimary)
                }
            }
        }
        // A tab is a quarter of the bar wide, so its label grows with the font size only up to a
        // limit. Beyond it a word such as "Timeline" would break in the middle. The TalkBack
        // label is the full text, and the system font size still applies everywhere else.
        val density = LocalDensity.current
        CompositionLocalProvider(
            LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(NAV_LABEL_MAX_FONT_SCALE)),
        ) {
            Text(
                text = item.label,
                style = if (selected) type.navLabelActive else type.navLabel,
                color = if (selected) colors.text1 else colors.text3,
                maxLines = 1,
            )
        }
    }
}

private const val NAV_LABEL_MAX_FONT_SCALE = 1.3f

private val RAIL_WIDTH = 96.dp
private val RAIL_GAP = 12.dp

/**
 * Navigation rail for tablets and foldables: the same destinations as [NjNavBar], stacked at the start
 * edge on `navBg`, each with the same 60 x 32 dp pill indicator and label. The caller chooses between
 * bar and rail by window width. The items fill the height and centre vertically. A [selectedIndex]
 * outside the items selects none.
 */
@Composable
fun NjNavRail(
    items: List<NjNavItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    require(items.size == NJ_NAV_BAR_ITEMS) {
        "The nav rail has exactly $NJ_NAV_BAR_ITEMS items, not ${items.size}."
    }
    Column(
        modifier = modifier
            .width(RAIL_WIDTH)
            .fillMaxHeight()
            .background(NjMastTheme.colors.navBg)
            .selectableGroup(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(RAIL_GAP, Alignment.CenterVertically),
    ) {
        items.forEachIndexed { index, item ->
            NjNavBarItem(
                item = item,
                selected = index == selectedIndex,
                onItemClick = { onSelect(index) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
