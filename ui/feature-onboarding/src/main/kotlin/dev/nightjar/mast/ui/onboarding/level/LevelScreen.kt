package dev.nightjar.mast.ui.onboarding.level

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.NetworkAccess
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.R
import dev.nightjar.mast.ui.onboarding.common.OnboardingFrame
import dev.nightjar.mast.ui.onboarding.common.StepTitle

/**
 * The level step (step 3 of 3).
 *
 * @param onDone runs once after the level is written. The flow then stores the first-run flag.
 * @param onBack goes back to the access step.
 */
@Composable
fun LevelScreen(
    onDone: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    animate: Boolean = true,
    viewModel: LevelViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val currentOnDone by rememberUpdatedState(onDone)
    LaunchedEffect(state.done) {
        if (state.done) currentOnDone()
    }
    LevelContent(
        state = state,
        onSelect = viewModel::select,
        onStart = viewModel::start,
        onBack = onBack,
        modifier = modifier,
        animate = animate,
    )
}

/** The stateless level layout, for tests and goldens. */
@Composable
@Suppress("UNUSED_PARAMETER")
fun LevelContent(
    state: LevelUiState,
    onSelect: (Level) -> Unit,
    onStart: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    animate: Boolean = true,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    OnboardingFrame(
        step = 3,
        ctaText = stringResource(if (state.saving) R.string.level_saving else R.string.level_start),
        onCta = onStart,
        ctaEnabled = !state.saving,
        onBack = onBack,
        modifier = modifier,
    ) {
        StepTitle(text = stringResource(R.string.level_title))
        Column(
            modifier = Modifier.selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        ) {
            state.options.forEachIndexed { index, option ->
                LevelCard(
                    option = option,
                    position = index + 1,
                    count = state.options.size,
                    selected = option.level == state.selected,
                    enabled = !state.saving,
                    onClick = { onSelect(option.level) },
                )
            }
        }
        // The reason of the engine is for the log only. The screen shows one plain sentence.
        if (state.error != null) {
            Text(
                text = stringResource(R.string.level_error_unknown),
                style = type.body,
                color = colors.text1,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@Composable
private fun LevelCard(
    option: LevelOption,
    position: Int,
    count: Int,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val name = stringResource(nameRes(option.level))
    val description = if (option.recommended) {
        stringResource(R.string.level_card_description_recommended, name, position, count)
    } else {
        stringResource(R.string.level_card_description, name, position, count)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) colors.surface2 else colors.surface1, NjMastTheme.shapes.card)
            .then(
                if (selected) {
                    Modifier.border(BorderStroke(2.dp, colors.primary), NjMastTheme.shapes.card)
                } else {
                    Modifier
                },
            )
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .semantics {
                contentDescription = description
                this.selected = selected
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NjSymbol(
                name = if (selected) "radio_button_checked" else "radio_button_unchecked",
                contentDescription = null,
                color = if (selected) colors.primary else colors.text4,
            )
            Text(name, style = type.cardTitle, color = colors.text1, modifier = Modifier.weight(1f, fill = false))
            if (option.recommended) NjTag(text = stringResource(R.string.level_recommended), emphasis = true)
        }
        Matrix(option = option, modifier = Modifier.padding(start = 32.dp))
    }
}

/**
 * A level card that only shows: the level name, the matrix of allowed network types, and a
 * "Current" tag and the selected look when [current] is true. It takes no input.
 */
@Composable
internal fun LevelSummaryCard(option: LevelOption, current: Boolean, modifier: Modifier = Modifier) {
    val colors = NjMastTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(if (current) colors.surface2 else colors.surface1, NjMastTheme.shapes.card)
            .then(
                if (current) {
                    Modifier.border(BorderStroke(2.dp, colors.primary), NjMastTheme.shapes.card)
                } else {
                    Modifier
                },
            )
            .semantics(mergeDescendants = true) { selected = current }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = stringResource(nameRes(option.level)),
                style = NjMastTheme.type.cardTitle,
                color = colors.text1,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (current) NjTag(text = stringResource(R.string.how_level_current), emphasis = true)
        }
        Matrix(option = option)
    }
}

/**
 * One square per network type: filled in the network hue when allowed, dashed with a cross when
 * blocked. The last square is the encryption rule.
 */
@Composable
private fun Matrix(option: LevelOption, modifier: Modifier = Modifier) {
    val colors = NjMastTheme.colors
    val encrypted = option.level != Level.WATCH
    Row(
        modifier = modifier.clearAndSetSemantics { },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        ChartNetworkType.entries.forEach { net ->
            val allowed = option.ladder[net] != NetworkAccess.Blocked
            Cell(label = netLabel(net)) {
                if (allowed) {
                    Box(Modifier.size(SQUARE).background(netColor(net), RoundedCornerShape(8.dp)))
                } else {
                    Dashed { NjSymbol(name = "close", contentDescription = null, color = colors.text3, size = 17.dp) }
                }
            }
        }
        Box(
            Modifier
                .width(1.dp)
                .height(SQUARE)
                .background(colors.line),
        )
        Cell(label = stringResource(if (encrypted) R.string.level_enc_required else R.string.level_enc_not_required)) {
            if (encrypted) {
                Box(
                    Modifier.size(SQUARE).background(colors.surface3, RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center,
                ) { NjSymbol(name = "lock", contentDescription = null, color = colors.text1, size = 17.dp) }
            } else {
                Dashed { NjSymbol(name = "lock_open", contentDescription = null, color = colors.text3, size = 17.dp) }
            }
        }
    }
}

@Composable
private fun Cell(label: String, square: @Composable () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        square()
        Text(label, style = NjMastTheme.type.mono, color = NjMastTheme.colors.text3)
    }
}

/** The blocked square: a hollow box with a dashed edge. */
@Composable
private fun Dashed(content: @Composable () -> Unit) {
    val colors = NjMastTheme.colors
    Box(
        modifier = Modifier
            .size(SQUARE)
            .background(Color.Transparent, RoundedCornerShape(8.dp))
            .border(BorderStroke(1.5.dp, colors.text4), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun netColor(net: ChartNetworkType): Color = when (net) {
    ChartNetworkType.FiveG -> NjMastTheme.colors.net5G
    ChartNetworkType.FourG -> NjMastTheme.colors.net4G
    ChartNetworkType.ThreeG -> NjMastTheme.colors.net3G
    ChartNetworkType.TwoG -> NjMastTheme.colors.net2G
}

private fun netLabel(net: ChartNetworkType): String = when (net) {
    ChartNetworkType.FiveG -> "5G"
    ChartNetworkType.FourG -> "4G"
    ChartNetworkType.ThreeG -> "3G"
    ChartNetworkType.TwoG -> "2G"
}

private fun nameRes(level: Level) = when (level) {
    Level.WATCH -> R.string.level_watch
    Level.GUARD -> R.string.level_guard
    Level.LOCKDOWN -> R.string.level_lockdown
}

private val SQUARE = 28.dp
