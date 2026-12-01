package dev.nightjar.mast.ui.protect.restore

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonRow
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjSection
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSheetTitle
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.home.ui.titleRes
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * The restore-everything flow: a sheet that first lists the settings that a restore puts back, then
 * restores them only when the user taps Restore, with the progress and the result. Other screens open
 * it too (Health).
 *
 * @param onClose closes the sheet.
 */
@Composable
fun RestoreEverythingEntry(onClose: () -> Unit, viewModel: RestoreViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.onSheetOpened() }
    RestoreEverythingSheet(
        state = state,
        onRestore = viewModel::onRestore,
        onClose = onClose,
    )
}

/** The stateless restore sheet. */
@Composable
fun RestoreEverythingSheet(
    state: RestoreUiState,
    onRestore: () -> Unit,
    onClose: () -> Unit,
) {
    val title = stringResource(R.string.restore_title)
    NjSheetScaffold(paneTitle = title, onDismiss = onClose) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = MAX_SHEET_HEIGHT)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m),
        ) {
            NjSheetTitle(title = title)
            when (state.step) {
                RestoreStep.NOT_AVAILABLE -> {
                    Body(stringResource(R.string.restore_not_available))
                    NjButton(stringResource(R.string.restore_close), onClose)
                }
                RestoreStep.IDLE -> {
                    Body(stringResource(R.string.restore_review_loading))
                    NjButton(stringResource(R.string.restore_cancel), onClose, style = NjButtonStyle.Tonal)
                }
                RestoreStep.REVIEW -> ReviewContent(state, onRestore, onClose)
                RestoreStep.RESTORING -> {
                    Body(
                        if (state.total > 0) {
                            stringResource(R.string.restore_running, state.restoredCount, state.total)
                        } else {
                            stringResource(R.string.restore_starting)
                        },
                    )
                    Body(stringResource(R.string.restore_running_note))
                    NjButton(stringResource(R.string.restore_close), onClose, style = NjButtonStyle.Outlined)
                }
                RestoreStep.DONE -> ResultContent(state, onRestore, onClose)
                RestoreStep.FAILED -> {
                    Body(stringResource(R.string.restore_failed))
                    NjButtonRow {
                        NjButton(stringResource(R.string.restore_close), onClose, style = NjButtonStyle.Outlined)
                        NjButton(stringResource(R.string.restore_try_again), onRestore, icon = "replay")
                    }
                }
            }
        }
    }
}

/** The review: what a restore puts back. Only the Restore button starts it; Cancel closes the sheet. */
@Composable
private fun ReviewContent(state: RestoreUiState, onRestore: () -> Unit, onClose: () -> Unit) {
    if (state.reviewKnown && state.review.isEmpty()) {
        Body(stringResource(R.string.restore_review_empty))
        NjButton(stringResource(R.string.restore_close), onClose)
        return
    }
    if (state.reviewKnown) {
        val restorable = state.review.count { it.stockSaved }
        val unsaved = state.review.size - restorable
        val line = listOfNotNull(
            pluralStringResource(R.plurals.restore_review_puts_back, restorable, restorable),
            pluralStringResource(R.plurals.restore_review_unsaved, unsaved, unsaved).takeIf { unsaved > 0 },
        ).joinToString(" ")
        Body(line)
        NjSectionLabel(
            title = stringResource(R.string.restore_review_changes),
            aside = stringResource(R.string.restore_review_aside),
        )
        // One row for each setting, with the feature name as the title and the SIM as the sub line.
        NjGroupedList(items = state.review, inSheet = true) { item -> ReviewRow(item) }
        Body(stringResource(R.string.restore_review_kept))
    } else {
        Body(stringResource(R.string.restore_review_line))
        Body(stringResource(R.string.restore_review_unknown))
    }
    NjButtonRow {
        NjButton(stringResource(R.string.restore_cancel), onClose, style = NjButtonStyle.Tonal)
        NjButton(stringResource(R.string.restore_confirm), onRestore)
    }
}

@Composable
private fun ReviewRow(item: RestoreReviewItem) {
    var technical by remember { mutableStateOf(false) }
    val title = stringResource(ShieldKey.of(item.featureId)?.titleRes() ?: R.string.restore_item_generic)
    val where = item.simIndex?.let { stringResource(R.string.restore_item_sim_name, it + 1) }
        ?: stringResource(R.string.restore_review_whole_phone)
    // A row with no word for a value keeps the hexadecimal text behind a Technical line, shown on a tap.
    val expandable = item.stockSaved && !(item.currentKey != null && item.stockKey != null)
    val end = if (!item.stockSaved) {
        stringResource(R.string.restore_review_not_saved)
    } else {
        val now = item.currentKey?.let { valueWord(it) } ?: stringResource(R.string.restore_review_changed)
        val stock = item.stockKey?.let { valueWord(it) } ?: stringResource(R.string.restore_review_stock)
        stringResource(R.string.restore_review_values, now, stock)
    }
    val sub = if (technical && expandable) {
        val hex = stringResource(
            R.string.restore_review_values,
            valueText(item.currentValue),
            valueText(item.stockValue),
        )
        listOf(where, stringResource(R.string.restore_review_technical_line, item.target, hex)).joinToString("\n")
    } else if (expandable) {
        stringResource(R.string.restore_review_technical_line, where, stringResource(R.string.restore_review_technical))
    } else {
        where
    }
    NjRow(
        title = title,
        sub = sub,
        end = end,
        onClick = if (expandable) ({ technical = !technical }) else null,
    )
}

@Composable
private fun valueWord(key: String): String = when (key) {
    "on" -> stringResource(R.string.protect_value_on)
    "off" -> stringResource(R.string.protect_value_off)
    else -> key.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

/** A journal value for the technical line: hexadecimal text, shortened when long, or "not set" when there is none. */
@Composable
private fun valueText(hex: String?): String = when {
    hex.isNullOrEmpty() -> stringResource(R.string.restore_review_not_set)
    hex.length > MAX_VALUE_CHARS -> hex.take(MAX_VALUE_CHARS) + "\u2026"
    else -> hex
}

private const val MAX_VALUE_CHARS = 24

@Composable
private fun ResultContent(state: RestoreUiState, onRestore: () -> Unit, onClose: () -> Unit) {
    Body(
        if (state.total > 0) {
            stringResource(R.string.restore_done, state.restoredCount, state.total)
        } else {
            stringResource(R.string.restore_no_changes)
        },
    )
    if (state.failedCount > 0) {
        Body(pluralStringResource(R.plurals.restore_done_failed, state.failedCount, state.failedCount))
    }
    if (state.reverted.isNotEmpty()) {
        NjSection(title = stringResource(R.string.restore_last))
        ItemList(state.reverted)
    }
    NjButtonRow {
        if (state.failedCount > 0) {
            NjButton(stringResource(R.string.restore_close), onClose, style = NjButtonStyle.Outlined)
            NjButton(stringResource(R.string.restore_try_again), onRestore, icon = "replay")
        } else {
            NjButton(stringResource(R.string.restore_close), onClose)
        }
    }
}

@Composable
private fun ItemList(items: List<RestoreItem>) {
    val formatter = remember { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT) }
    NjGroupedList(items = items) { item ->
        val time = formatter.format(Instant.ofEpochMilli(item.atMs).atZone(ZoneId.systemDefault()))
        val where = item.simIndex?.let { stringResource(R.string.restore_item_sim, item.target, it + 1) } ?: item.target
        val readBack = item.readBack?.let { stringResource(it.textRes()) }
        NjRow(
            title = stringResource(ShieldKey.of(item.featureId)?.titleRes() ?: R.string.restore_item_generic),
            sub = listOfNotNull(stringResource(R.string.restore_item_time, where, time), readBack).joinToString("\n"),
        )
    }
}

private fun ReadBack.textRes(): Int = when (this) {
    ReadBack.MATCHES -> R.string.restore_readback_matches
    ReadBack.DIFFERS -> R.string.restore_readback_differs
    ReadBack.NOT_READ -> R.string.restore_readback_not_read
}

@Composable
private fun Body(text: String) {
    Text(text = text, style = NjMastTheme.type.body, color = NjMastTheme.colors.text2)
}

private val MAX_SHEET_HEIGHT = 560.dp
