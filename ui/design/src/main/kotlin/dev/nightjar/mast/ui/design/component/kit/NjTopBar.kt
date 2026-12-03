package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MediumTopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** Highest number of icon buttons at the end of the top bar. */
const val NJ_TOP_BAR_MAX_ACTIONS: Int = 2

/**
 * One icon button at the end of [NjTopBar]. [icon] is a Material Symbols name from
 * `NjSymbols.names`. [contentDescription] is what TalkBack reads.
 */
@Immutable
data class NjTopBarAction(
    val icon: String,
    val contentDescription: String,
    val onClick: () -> Unit,
)

/**
 * Kit top bar: 56 dp high, 22 sp regular title, no fill change when content scrolls under it, start padding 8 dp, end padding 4 dp.
 *
 * The start shows a back button when [onBack] is set, or the brand mark when [brandMark] is set.
 * With a brand mark the title uses the brand style. The end holds at most
 * [NJ_TOP_BAR_MAX_ACTIONS] icon buttons, after an optional [trailing] slot (the monitoring pill on
 * Status). The title wraps at large font scales, so the bar grows
 * instead of cutting the title.
 */
@Composable
fun NjTopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    brandMark: (@Composable () -> Unit)? = null,
    actions: List<NjTopBarAction> = emptyList(),
    trailing: (@Composable () -> Unit)? = null,
) {
    require(actions.size <= NJ_TOP_BAR_MAX_ACTIONS) {
        "The top bar holds at most $NJ_TOP_BAR_MAX_ACTIONS icon buttons, not ${actions.size}."
    }
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = NjMastTheme.sizes.topBar)
            .padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (onBack != null) {
            NjIconButton(
                icon = "arrow_back",
                contentDescription = stringResource(R.string.design_kit_back),
                onClick = onBack,
            )
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .padding(start = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (brandMark != null) brandMark()
            // A blank title draws nothing, so TalkBack never lands on an empty heading.
            if (title.isNotBlank()) {
                Text(
                    text = title,
                    style = if (brandMark != null) type.brand else type.topTitle,
                    color = colors.text1,
                    modifier = Modifier.semantics { heading() },
                )
            }
        }
        if (trailing != null) trailing()
        actions.forEach { action ->
            NjIconButton(
                icon = action.icon,
                contentDescription = action.contentDescription,
                onClick = action.onClick,
            )
        }
    }
}

/**
 * Kit icon button (kit.css `.n-ib`): a 48 dp round hit area with a 24 dp [icon] glyph in `text2`.
 * [icon] is a Material Symbols name. Unknown names draw the fallback glyph.
 * Every icon-only button needs a [contentDescription]. A blank one is a programming error.
 */
@Composable
fun NjIconButton(
    icon: String,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    require(contentDescription.isNotBlank()) { "An icon button needs a content description." }
    val size = NjMastTheme.sizes.iconButton
    Box(
        modifier = modifier
            .size(size)
            .clip(NjMastTheme.shapes.pill)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        // The glyph is decorative. The button itself carries the label.
        NjSymbol(
            name = icon,
            contentDescription = null,
            color = NjMastTheme.colors.text2,
        )
    }
}

/**
 * Collapsing top bar for detail screens: a medium app bar whose large title shrinks to the 22 sp
 * title when the content scrolls. Use the [scrollBehavior] from [rememberNjCollapsingScrollBehavior]
 * and pass its nested scroll connection to the scrolling content.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NjCollapsingTopBar(
    title: String,
    scrollBehavior: TopAppBarScrollBehavior?,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    actions: List<NjTopBarAction> = emptyList(),
) {
    require(actions.size <= NJ_TOP_BAR_MAX_ACTIONS) {
        "The top bar holds at most $NJ_TOP_BAR_MAX_ACTIONS icon buttons, not ${actions.size}."
    }
    val colors = NjMastTheme.colors
    MediumTopAppBar(
        title = {
            Text(
                text = title,
                color = colors.text1,
                modifier = Modifier.semantics { heading() },
            )
        },
        modifier = modifier,
        navigationIcon = {
            if (onBack != null) {
                NjIconButton(
                    icon = "arrow_back",
                    contentDescription = stringResource(R.string.design_kit_back),
                    onClick = onBack,
                )
            }
        },
        actions = {
            actions.forEach { action ->
                NjIconButton(
                    icon = action.icon,
                    contentDescription = action.contentDescription,
                    onClick = action.onClick,
                )
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = colors.bg,
            scrolledContainerColor = colors.bg,
            navigationIconContentColor = colors.text2,
            titleContentColor = colors.text1,
            actionIconContentColor = colors.text2,
        ),
        scrollBehavior = scrollBehavior,
    )
}

/** The exit-until-collapsed scroll behaviour of [NjCollapsingTopBar]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun rememberNjCollapsingScrollBehavior(): TopAppBarScrollBehavior =
    TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
