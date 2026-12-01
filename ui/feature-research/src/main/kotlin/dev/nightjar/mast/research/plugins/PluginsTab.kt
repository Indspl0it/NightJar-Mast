package dev.nightjar.mast.research.plugins

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.getValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.research.ui.ResearchTile
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSwitch
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R

/** The MIME types that the import picker offers. Many file managers have no YAML type. */
private val YAML_TYPES = arrayOf(
    "application/yaml",
    "application/x-yaml",
    "text/yaml",
    "text/x-yaml",
    "text/plain",
    "application/octet-stream",
)

/** The most problems listed; the rest are counted in the last line. */
private const val PROBLEMS_SHOWN = 20

/** The Plug-ins tab with its view model. */
@Composable
fun PluginsTabRoute(viewModel: PluginsViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    PluginsTab(
        state = state,
        onImport = viewModel::importFrom,
        onTemplate = viewModel::requestTemplate,
        onExport = viewModel::requestExport,
        onWrite = viewModel::writeTo,
        onCancelWrite = viewModel::cancelWrite,
        onDisabled = viewModel::setDisabled,
        onDelete = viewModel::delete,
        onDismiss = viewModel::dismiss,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PluginsTab(
    state: PluginsUiState,
    onImport: (android.net.Uri) -> Unit,
    onTemplate: () -> Unit,
    onExport: (String) -> Unit,
    onWrite: (android.net.Uri) -> Unit,
    onCancelWrite: () -> Unit,
    onDisabled: (String, Boolean) -> Unit,
    onDelete: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImport(uri)
    }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/yaml")) { uri ->
        if (uri != null) onWrite(uri) else onCancelWrite()
    }
    LaunchedEffect(state.pendingWrite) {
        val pending = state.pendingWrite ?: return@LaunchedEffect
        if (runCatching { saver.launch(pending.fileName) }.isFailure) onCancelWrite()
    }

    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        ImportResult(state.import, onDismiss)
        state.notice?.let { Message(stringResource(noticeRes(it)), onDismiss) }
        NjEmptyLine(stringResource(R.string.plugins_help))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
            verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        ) {
            NjButton(
                text = stringResource(R.string.plugins_import),
                onClick = { runCatching { picker.launch(YAML_TYPES) } },
                style = NjButtonStyle.Primary,
                icon = "add",
                enabled = state.import != PluginImport.Working,
            )
            NjButton(
                text = stringResource(R.string.plugins_template),
                onClick = onTemplate,
                style = NjButtonStyle.Tonal,
                icon = "description",
            )
        }
        if (!state.runtimeAvailable) NjEmptyLine(stringResource(R.string.plugins_no_runtime))
        NjSectionLabel(title = stringResource(R.string.plugins_list))
        when {
            state.loading -> NjEmptyLine(stringResource(R.string.plugins_loading))
            state.plugins.isEmpty() -> NjEmptyLine(stringResource(R.string.plugins_empty))
            else -> state.plugins.forEach { row ->
                PluginTile(
                    row = row,
                    onDisabled = { onDisabled(row.id, it) },
                    onExport = { onExport(row.id) },
                    onDelete = { onDelete(row.id) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PluginTile(
    row: PluginRow,
    onDisabled: (Boolean) -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val version = row.version
    val sub = when {
        !row.valid || version == null -> stringResource(R.string.plugins_row_invalid)
        row.disabled -> stringResource(R.string.plugins_row_sub_off, version)
        else -> stringResource(R.string.plugins_row_sub, version)
    }
    ResearchTile {
        Text(row.id, style = type.rowTitle, color = colors.text1)
        Text(sub, style = type.rowSub, color = colors.text2)
        if (row.valid) {
            Text(
                if (row.required.isEmpty()) {
                    stringResource(R.string.plugins_needs_none)
                } else {
                    stringResource(R.string.plugins_needs, row.required.joinToString())
                },
                style = type.rowSub,
                color = colors.text2,
            )
            Text(
                when (row.availability) {
                    PluginAvailability.AVAILABLE -> stringResource(R.string.plugins_available)
                    PluginAvailability.MISSING_CAPABILITY ->
                        stringResource(R.string.plugins_not_available, row.missing.joinToString())
                    PluginAvailability.UNKNOWN -> stringResource(R.string.plugins_availability_unknown)
                },
                style = type.rowSub,
                color = colors.text1,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.plugins_on),
                    style = type.rowTitle,
                    color = colors.text1,
                    modifier = Modifier.weight(1f),
                )
                NjSwitch(
                    checked = !row.disabled,
                    onCheckedChange = { on -> onDisabled(!on) },
                    contentDescription = stringResource(R.string.plugins_on),
                )
            }
        }
        // Delete applies at once. The plug-in file stays in the export, if the user saved one.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
            NjButton(
                text = stringResource(R.string.plugins_export),
                onClick = onExport,
                style = NjButtonStyle.Tonal,
                icon = "ios_share",
            )
            NjButton(
                text = stringResource(R.string.plugins_delete),
                onClick = onDelete,
                style = NjButtonStyle.Tonal,
                icon = "delete",
            )
        }
    }
}

@Composable
private fun ImportResult(import: PluginImport, onDismiss: () -> Unit) {
    when (import) {
        PluginImport.Idle -> Unit
        PluginImport.Working -> Message(stringResource(R.string.plugins_working), null)
        is PluginImport.Done -> Message(
            if (import.replaced == null) {
                stringResource(R.string.plugins_done, import.id, import.version)
            } else {
                stringResource(R.string.plugins_done_replaced, import.id, import.version, import.replaced)
            },
            onDismiss,
        )
        is PluginImport.NotNewer ->
            Message(stringResource(R.string.plugins_not_newer, import.id, import.stored, import.imported), onDismiss)
        PluginImport.TooLarge -> Message(stringResource(R.string.plugins_too_large), onDismiss)
        PluginImport.Failed -> Message(stringResource(R.string.plugins_failed), onDismiss)
        is PluginImport.Invalid -> {
            val shown = import.problems.sortedWith(compareBy(nullsLast()) { it.line }).take(PROBLEMS_SHOWN)
            val lines = shown.map { problem ->
                val text = if (problem.path.isEmpty()) problem.message else "${problem.path}: ${problem.message}"
                val line = problem.line
                if (line == null) {
                    stringResource(R.string.plugins_problem, text)
                } else {
                    stringResource(R.string.plugins_problem_line, line, text)
                }
            }
            val more = import.problems.size - shown.size
            Message(
                buildString {
                    append(stringResource(R.string.plugins_invalid))
                    lines.forEach { append('\n').append(it) }
                    if (more > 0) append("\n+").append(more)
                },
                onDismiss,
            )
        }
    }
}

private fun noticeRes(notice: PluginNotice): Int = when (notice) {
    PluginNotice.DELETED -> R.string.plugins_deleted
    PluginNotice.DELETE_FAILED -> R.string.plugins_delete_failed
    PluginNotice.SAVED -> R.string.plugins_saved
    PluginNotice.SAVE_FAILED -> R.string.plugins_save_failed
    PluginNotice.NO_TEMPLATE -> R.string.plugins_no_template
    PluginNotice.CHANGE_FAILED -> R.string.plugins_change_failed
}

@Composable
private fun Message(text: String, onDismiss: (() -> Unit)?) {
    ResearchTile {
        Text(text, style = NjMastTheme.type.rowTitle, color = NjMastTheme.colors.text1)
        if (onDismiss != null) {
            NjButton(
                text = stringResource(R.string.plugins_close),
                onClick = onDismiss,
                style = NjButtonStyle.Tonal,
            )
        }
    }
}
