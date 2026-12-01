package dev.nightjar.mast.research.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.component.kit.NjIconButton
import dev.nightjar.mast.ui.design.component.kit.NjSwitch
import dev.nightjar.mast.ui.design.component.kit.NjTopBarAction
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R

/**
 * Top bar of a Research tool: back button, a title and an optional sub line, and at most two icon
 * buttons. The sub line can carry a small live dot (the Live log). The kit top bar has no sub line.
 */
@Composable
fun ResearchTopBar(
    title: String,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    live: Boolean = false,
    actions: List<NjTopBarAction> = emptyList(),
) {
    require(actions.size <= 2) { "The top bar holds at most two icon buttons." }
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
                contentDescription = stringResource(R.string.research_back),
                onClick = onBack,
            )
        }
        Column(modifier = Modifier.weight(1f).padding(start = 8.dp)) {
            Text(
                text = title,
                style = type.topTitle,
                color = colors.text1,
                modifier = Modifier.semantics { heading() },
            )
            if (!subtitle.isNullOrBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (live) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(colors.primary))
                    }
                    Text(text = subtitle, style = type.rowSub, color = colors.text2)
                }
            }
        }
        actions.forEach { action ->
            NjIconButton(icon = action.icon, contentDescription = action.contentDescription, onClick = action.onClick)
        }
    }
}

/**
 * The frame of a Research tool screen: top bar, and a scrolling column with the side gutter. Content that scrolls by itself (the Live log) does not use this frame.
 */
@Composable
fun ResearchScaffold(
    title: String,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    actions: List<NjTopBarAction> = emptyList(),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        ResearchTopBar(title = title, onBack = onBack, subtitle = subtitle, actions = actions)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = NjMastTheme.spacing.screenSide)
                .padding(bottom = NjMastTheme.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        ) {
            content()
        }
    }
}

/**
 * A filled tile on `surface1` with a small title, for a block of values, hex or YAML. The content
 * stays in the column; a caller that needs a sideways scroll adds it inside.
 */
@Composable
fun ResearchTile(
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = NjMastTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.tile)
            .background(colors.surface1)
            .padding(NjMastTheme.spacing.m),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs),
    ) {
        if (title != null) {
            Text(text = title, style = NjMastTheme.type.rowSub, color = colors.text2)
        }
        content()
    }
}

/**
 * A list row with a monospace title, for file names, paths and capture names. Same geometry as the
 * kit row. [lead] is a Material Symbols name. [end] is a short fact at the end of the row.
 * [selected] tints the row with the primary container.
 */
@Composable
fun ResearchMonoRow(
    title: String,
    modifier: Modifier = Modifier,
    sub: String? = null,
    lead: String? = null,
    leadActive: Boolean = false,
    end: String? = null,
    chevron: Boolean = false,
    selected: Boolean = false,
    mono: Boolean = true,
    onClick: (() -> Unit)? = null,
    trail: (@Composable () -> Unit)? = null,
    below: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val click = if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(if (selected) colors.primaryContainer else Color.Transparent)
            .heightIn(min = 52.dp)
            .then(click)
            .padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (lead != null) {
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                NjSymbol(
                    name = lead,
                    contentDescription = null,
                    color = if (leadActive) colors.primary else colors.text2,
                    size = 20.dp,
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, style = if (mono) type.mono else type.rowTitle, color = colors.text1)
            if (!sub.isNullOrBlank()) Text(text = sub, style = type.rowSub, color = colors.text2)
            below?.invoke(this)
        }
        if (!end.isNullOrBlank()) {
            Text(text = end, style = type.rowSub, color = colors.text2, textAlign = TextAlign.End)
        }
        trail?.invoke()
        if (chevron) NjSymbol(name = "chevron_right", contentDescription = null, color = colors.text4, size = 20.dp)
    }
}

/** A grouped list row with a title, a sub line and a switch. The whole row toggles. */
@Composable
fun ResearchSwitchRow(
    title: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    sub: String? = null,
    enabled: Boolean = true,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.card)
            .background(colors.surface1)
            .heightIn(min = 52.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, style = type.rowTitle, color = colors.text1)
            if (!sub.isNullOrBlank()) Text(text = sub, style = type.rowSub, color = colors.text2)
        }
        NjSwitch(checked = checked, onCheckedChange = onChange, enabled = enabled, modifier = Modifier.clearAndSetSemantics {})
    }
}

/** One step of [ResearchSteps]. */
data class ResearchStep(val label: String, val done: Boolean, val current: Boolean)

/**
 * The step strip of a wizard: a small circle with a check or the number, and the step name under it.
 * The current step uses the primary fill; a finished step uses the tonal fill with a check.
 */
@Composable
fun ResearchSteps(steps: List<ResearchStep>, modifier: Modifier = Modifier) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        steps.forEachIndexed { index, step ->
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val fill = when {
                    step.current -> colors.primary
                    step.done -> colors.primaryContainer
                    else -> colors.surface3
                }
                val ink = when {
                    step.current -> colors.onPrimary
                    step.done -> colors.primary
                    else -> colors.text3
                }
                Box(Modifier.size(STEP_SIZE).clip(CircleShape).background(fill), contentAlignment = Alignment.Center) {
                    if (step.done && !step.current) {
                        NjSymbol(name = "check", contentDescription = null, color = ink, size = 16.dp)
                    } else {
                        Text(text = (index + 1).toString(), style = type.tag, color = ink)
                    }
                }
                Text(
                    text = step.label,
                    style = type.chartAxis,
                    color = if (step.current) colors.text1 else colors.text3,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** One figure of [ResearchStats]: a value, an optional small unit after it, and a label under it. */
data class ResearchStat(val value: String, val label: String, val unit: String? = null)

/** A row of equal figure tiles on `surface1`, for example "6 captures". */
@Composable
fun ResearchStats(stats: List<ResearchStat>, modifier: Modifier = Modifier) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        stats.forEach { stat ->
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(NjMastTheme.shapes.tile)
                    .background(colors.surface1)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(text = stat.value, style = type.bigNumber, color = colors.text1)
                    if (!stat.unit.isNullOrBlank()) {
                        Text(text = " ${stat.unit}", style = type.rowSub, color = colors.text3)
                    }
                }
                Text(text = stat.label, style = type.rowSub, color = colors.text2)
            }
        }
    }
}

private val STEP_SIZE: Dp = 24.dp
