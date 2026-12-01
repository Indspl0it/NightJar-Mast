package dev.nightjar.mast.ui.protect.rules.wifi

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSnackbarHost
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideNotice
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideRuleCard

/**
 * The Wi-Fi rules screen (`Rules("wifi")`).
 *
 * @param onBack goes back.
 */
@Composable
fun WifiRulesRoute(onBack: () -> Unit, viewModel: WifiRulesViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val noticeText = state.rules.notice?.let { stringResource(it.textRes()) }
    LaunchedEffect(state.rules.notice) {
        if (noticeText != null) {
            viewModel.onNoticeShown()
            snackbar.showSnackbar(noticeText)
        }
    }
    Box(modifier = Modifier.fillMaxSize()) {
        WifiRulesScreen(state = state, onBack = onBack, onChoice = viewModel::onChoice)
        NjSnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
    }
}

/** The stateless Wi-Fi rules screen. */
@Composable
fun WifiRulesScreen(state: WifiRulesUiState, onBack: () -> Unit, onChoice: (String, String?) -> Unit) {
    val spacing = NjMastTheme.spacing
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(NjMastTheme.colors.bg),
    ) {
        NjTopBar(title = stringResource(R.string.rules_wifi_title), onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide, vertical = spacing.m),
            verticalArrangement = Arrangement.spacedBy(spacing.screenGap),
        ) {
            Body(stringResource(R.string.rules_wifi_intro))
            val counts = state.counts
            val countRows = when {
                counts != null -> listOf(ROW_FAMILIAR, ROW_NEW)
                state.countsUnreadable -> listOf(ROW_COUNTS_UNREADABLE)
                else -> emptyList()
            }
            NjGroupedList(items = listOf(ROW_NOW) + countRows) { row ->
                when (row) {
                    ROW_NOW -> NjRow(
                        title = stringResource(R.string.rules_wifi_now),
                        sub = stringResource(state.now.textRes()),
                        lead = { NjRowLead("lan") },
                    )
                    ROW_FAMILIAR -> NjRow(
                        title = stringResource(R.string.rules_wifi_familiar_count),
                        sub = stringResource(R.string.rules_wifi_familiar_count_sub),
                        end = counts?.familiar?.toString(),
                        lead = { NjRowLead("wifi") },
                    )
                    ROW_NEW -> NjRow(
                        title = stringResource(R.string.rules_wifi_new_count),
                        sub = stringResource(R.string.rules_wifi_new_count_sub),
                        end = counts?.seenNew?.toString(),
                        lead = { NjRowLead("wifi_1_bar") },
                    )
                    else -> NjRow(
                        title = stringResource(R.string.rules_wifi_counts_title),
                        sub = stringResource(R.string.rules_wifi_counts_unreadable),
                        lead = { NjRowLead("wifi") },
                    )
                }
            }
            state.rules.rows.forEach { row ->
                OverrideRuleCard(
                    row = row,
                    title = stringResource(R.string.rules_wifi_calling),
                    sub = stringResource(R.string.rules_wifi_calling_sub),
                    saving = row.featureId in state.rules.saving,
                    choiceLabel = { value -> stringResource(choiceRes(value)) },
                    choiceSub = { value -> choiceSubRes(value)?.let { stringResource(it) } },
                    onChoice = { value -> onChoice(row.featureId, value) },
                )
            }
        }
    }
}

private const val ROW_NOW = 0
private const val ROW_FAMILIAR = 1
private const val ROW_NEW = 2
private const val ROW_COUNTS_UNREADABLE = 3

internal fun choiceRes(value: String?): Int = when (value) {
    null -> R.string.rules_wifi_choice_level
    VOWIFI_FAMILIAR_ONLY -> R.string.rules_wifi_choice_familiar
    VOWIFI_ALLOWED -> R.string.rules_wifi_choice_allowed
    VOWIFI_OFF -> R.string.rules_wifi_choice_off
    else -> R.string.rules_wifi_choice_other
}

/** The line under a Wi-Fi calling choice. Each line says what the choice does to Wi-Fi calling. */
internal fun choiceSubRes(value: String?): Int? = when (value) {
    null -> R.string.rules_wifi_choice_level_sub
    VOWIFI_FAMILIAR_ONLY -> R.string.rules_wifi_choice_familiar_sub
    VOWIFI_ALLOWED -> R.string.rules_wifi_choice_allowed_sub
    VOWIFI_OFF -> R.string.rules_wifi_choice_off_sub
    else -> null
}

private fun WifiNow.textRes(): Int = when (this) {
    WifiNow.NOT_AVAILABLE -> R.string.rules_wifi_now_not_available
    WifiNow.UNKNOWN -> R.string.rules_wifi_now_unknown
    WifiNow.OFF -> R.string.rules_wifi_now_off
    WifiNow.FAMILIAR -> R.string.rules_wifi_now_familiar
    WifiNow.UNFAMILIAR -> R.string.rules_wifi_now_unfamiliar
    WifiNow.CANNOT_TELL -> R.string.rules_wifi_now_cannot_tell
}

private fun OverrideNotice.textRes(): Int = when (this) {
    OverrideNotice.NOT_AVAILABLE_YET -> R.string.rules_wifi_not_available
    OverrideNotice.SAVED -> R.string.rules_wifi_saved
    OverrideNotice.FAILED -> R.string.rules_wifi_failed
}

@Composable
private fun Body(text: String) {
    Text(text = text, style = NjMastTheme.type.body, color = NjMastTheme.colors.text2)
}
