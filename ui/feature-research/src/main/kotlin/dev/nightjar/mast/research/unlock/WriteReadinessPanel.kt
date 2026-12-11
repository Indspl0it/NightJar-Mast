package dev.nightjar.mast.research.unlock

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R

/**
 * The write conditions with their view model, for a Research tool that writes.
 */
@Composable
fun WriteReadinessRoute(
    modifier: Modifier = Modifier,
    viewModel: WriteReadinessViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    WriteReadinessPanel(state = state, modifier = modifier)
}

/**
 * The write conditions without a view model, for screenshot tests: one row for each condition with a
 * mark and a sentence, and the limit of a write. A condition that is not met is a plain fact, not a fault.
 */
@Composable
fun WriteReadinessPanel(
    state: WriteReadinessUiState,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        if (state.loading) {
            NjEmptyLine(stringResource(R.string.research_unlock_checking))
        } else {
            NjGroupedList(items = state.checks) { result -> CheckRow(result) }
        }
    }
}

/** One condition: a mark and two lines. The mark has a spoken status, so colour never carries the meaning alone. */
@Composable
private fun CheckRow(result: CheckResult) {
    val (icon, statusRes) = when (result.status) {
        CheckStatus.MET -> "check_circle" to R.string.research_unlock_status_met
        CheckStatus.NOT_MET -> "remove_circle_outline" to R.string.research_unlock_status_not_met
        CheckStatus.UNKNOWN -> "help" to R.string.research_unlock_status_unknown
    }
    NjRow(
        title = stringResource(checkTitle(result.check)),
        sub = stringResource(reasonText(result.reason)),
        lead = { NjRowLead(icon = icon, contentDescription = stringResource(statusRes)) },
    )
}

private fun checkTitle(check: UnlockCheck): Int = when (check) {
    UnlockCheck.RESEARCH_MODE -> R.string.research_unlock_check_research
}

internal fun reasonText(reason: UnlockReason): Int = when (reason) {
    UnlockReason.RESEARCH_ON -> R.string.research_unlock_reason_research_on
    UnlockReason.RESEARCH_OFF -> R.string.research_unlock_reason_research_off
    UnlockReason.RESEARCH_UNKNOWN -> R.string.research_unlock_reason_research_unknown
}
