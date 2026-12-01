package dev.nightjar.mast.ui.status.check.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSheetTitle
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.status.R
import dev.nightjar.mast.ui.status.check.vm.MuteChoice
import dev.nightjar.mast.ui.status.check.vm.MuteSheetState
import dev.nightjar.mast.ui.status.check.vm.MuteSheetViewModel
import dev.nightjar.mast.ui.status.check.vm.MuteStep
import dev.nightjar.mast.ui.status.ui.checkTitle

/** The mute sheet destination of one check. It closes itself when the mute is saved. */
@Composable
fun MuteSheetRoute(
    route: Route.MuteSheet,
    onClose: () -> Unit,
    viewModel: MuteSheetViewModel = hiltViewModel(),
) {
    LaunchedEffect(viewModel, route.checkId) { viewModel.show(route.checkId) }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(state.step) { if (state.step == MuteStep.DONE) onClose() }
    MuteSheetContent(state, viewModel::choose, viewModel::save, onClose)
}

/** The stateless mute sheet. */
@Composable
fun MuteSheetContent(
    state: MuteSheetState,
    onChoose: (MuteChoice) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val kind: CheckKind = state.kind ?: CheckKind.ENCRYPTION
    val spacing = NjMastTheme.spacing
    NjSheetScaffold(paneTitle = stringResource(R.string.check_mute_sheet_title, stringResource(checkTitle(kind))), onDismiss = onDismiss, modifier = modifier) {
        NjSheetTitle(title = stringResource(R.string.check_mute_sheet_title, stringResource(checkTitle(kind))))
        if (!state.available) {
            Text(
                text = stringResource(R.string.check_mute_sheet_unavailable),
                style = NjMastTheme.type.body,
                color = NjMastTheme.colors.text2,
            )
            return@NjSheetScaffold
        }
        Column(verticalArrangement = Arrangement.spacedBy(spacing.m)) {
            NjSegmented(
                segments = listOf(
                    NjSegment(stringResource(R.string.check_mute_sheet_one_hour)),
                    NjSegment(stringResource(R.string.check_mute_sheet_tomorrow)),
                    NjSegment(stringResource(R.string.check_mute_sheet_unmuted)),
                ),
                selectedIndex = state.choice.ordinal,
                onSelect = { onChoose(MuteChoice.entries[it]) },
                modifier = Modifier.fillMaxWidth(),
            )
            Effect(
                stays = listOf(R.string.check_mute_sheet_stays_1, R.string.check_mute_sheet_stays_2),
                stops = listOf(R.string.check_mute_sheet_stops_1),
            )
            if (state.step == MuteStep.FAILED) {
                Text(
                    text = stringResource(R.string.check_mute_sheet_failed),
                    style = NjMastTheme.type.rowSub,
                    color = NjMastTheme.colors.text2,
                )
            }
            NjButton(
                text = stringResource(
                    if (state.step == MuteStep.SAVING) R.string.check_mute_sheet_saving else actionText(state.choice),
                ),
                onClick = onSave,
                enabled = state.step != MuteStep.SAVING,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private fun actionText(choice: MuteChoice): Int = when (choice) {
    MuteChoice.ONE_HOUR -> R.string.check_mute_sheet_action_one_hour
    MuteChoice.UNTIL_TOMORROW -> R.string.check_mute_sheet_action_tomorrow
    MuteChoice.UNTIL_UNMUTED -> R.string.check_mute_sheet_action_unmuted
}

@Composable
private fun Effect(stays: List<Int>, stops: List<Int>) {
    NjCard {
        Column(
            modifier = Modifier.padding(NjMastTheme.spacing.m),
            verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        ) {
            NjSectionLabel(title = stringResource(R.string.check_mute_sheet_stays))
            stays.forEach { Line(stringResource(it)) }
            NjSectionLabel(title = stringResource(R.string.check_mute_sheet_stops))
            stops.forEach { Line(stringResource(it)) }
        }
    }
}

@Composable
private fun Line(text: String) {
    Text(text = text, style = NjMastTheme.type.rowSub, color = NjMastTheme.colors.text2)
}
