package dev.nightjar.mast.ui.protect.rules.untrusted

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.ui.design.component.kit.NjBanner
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R

/**
 * The untrusted cells screen (`Rules("untrusted")`).
 *
 * @param onBack goes back.
 */
@Composable
fun UntrustedCellsRoute(onBack: () -> Unit, viewModel: UntrustedCellsViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    UntrustedCellsScreen(state = state, onBack = onBack)
}

/** The stateless untrusted cells screen. */
@Composable
fun UntrustedCellsScreen(state: UntrustedCellsUiState, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val spacing = NjMastTheme.spacing
    Column(modifier = modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        NjTopBar(title = stringResource(R.string.untrusted_title), onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide, vertical = spacing.m),
            verticalArrangement = Arrangement.spacedBy(spacing.screenGap),
        ) {
            when {
                state.loading -> NjEmptyLine(text = stringResource(R.string.untrusted_loading), icon = "block")
                !state.available -> NjEmptyLine(text = stringResource(R.string.untrusted_not_visible), icon = "info")
                state.cells.isEmpty() -> NjEmptyLine(text = stringResource(R.string.untrusted_empty), icon = "block")
                else -> {
                    NjBanner(
                        text = pluralStringResource(R.plurals.untrusted_avoided, state.cells.size, state.cells.size),
                        icon = "block",
                        sub = stringResource(R.string.untrusted_avoided_sub),
                    )
                    NjGroupedList(items = state.cells) { cell ->
                        NjRow(
                            title = cell.cellId?.let { stringResource(R.string.untrusted_cell_id, it) }
                                ?: stringResource(R.string.untrusted_cell_unnamed),
                            sub = cellLine(cell),
                            lead = { NjRowLead("cell_tower") },
                        )
                    }
                }
            }
            NjBanner(text = stringResource(R.string.untrusted_how_to_mark), icon = "info", compact = true)
        }
    }
}

/** "2G · ARFCN 62 · PLMN 001-01": the generation, then the channel or PLMN that the key holds. */
@Composable
private fun cellLine(cell: UntrustedCell): String {
    val generation = when (cell.generation) {
        CellGeneration.G2 -> stringResource(R.string.untrusted_gen_2g)
        CellGeneration.G3 -> stringResource(R.string.untrusted_gen_3g)
        CellGeneration.G4 -> stringResource(R.string.untrusted_gen_4g)
        CellGeneration.G5 -> stringResource(R.string.untrusted_gen_5g)
        CellGeneration.OTHER -> null
    }
    return listOfNotNull(
        generation,
        cell.arfcn?.let { stringResource(R.string.untrusted_arfcn, it) },
        cell.plmn?.let { stringResource(R.string.untrusted_plmn, it) },
    ).joinToString(" · ")
}
