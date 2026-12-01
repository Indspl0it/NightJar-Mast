package dev.nightjar.mast.app.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.component.kit.NjNavBar
import dev.nightjar.mast.ui.design.component.kit.NjNavItem
import dev.nightjar.mast.ui.design.component.kit.NjNavRail
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** The window width from which the five tabs sit in a rail on the start side, not in a bar. */
internal val RAIL_MIN_WIDTH = 600.dp

/** The kit items of the five tabs. Only Timeline carries the unread count. */
@Composable
private fun tabItems(unread: Int?): List<NjNavItem> = ShellTab.entries.map { tab ->
    NjNavItem(
        label = stringResource(tab.label),
        icon = tab.icon,
        unread = if (tab == ShellTab.TIMELINE) (unread ?: 0).coerceAtLeast(0) else 0,
    )
}

/** The kit bottom bar. The area of the system navigation bar gets the bar colour. */
@Composable
internal fun ShellNavBar(
    selectedTab: ShellTab?,
    unread: Int?,
    onSelectTab: (ShellTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(NjMastTheme.colors.navBg)
            .windowInsetsPadding(
                WindowInsets.navigationBars.union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
            ),
    ) {
        NjNavBar(
            items = tabItems(unread),
            selectedIndex = selectedTab?.ordinal ?: -1,
            onSelect = { ShellTab.entries.getOrNull(it)?.let(onSelectTab) },
        )
    }
}

/** The kit rail for windows of [RAIL_MIN_WIDTH] or more. It keeps clear of the system bars. */
@Composable
internal fun ShellNavRail(
    selectedTab: ShellTab?,
    unread: Int?,
    onSelectTab: (ShellTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    NjNavRail(
        items = tabItems(unread),
        selectedIndex = selectedTab?.ordinal ?: -1,
        onSelect = { ShellTab.entries.getOrNull(it)?.let(onSelectTab) },
        modifier = modifier.windowInsetsPadding(
            WindowInsets.systemBars.union(WindowInsets.displayCutout)
                .only(WindowInsetsSides.Top + WindowInsetsSides.Bottom + WindowInsetsSides.Start),
        ),
    )
}
