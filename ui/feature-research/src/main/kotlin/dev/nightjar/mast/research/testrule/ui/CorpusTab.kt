package dev.nightjar.mast.research.testrule.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.research.testrule.corpus.CorpusAvailability
import dev.nightjar.mast.research.testrule.corpus.CorpusScore
import dev.nightjar.mast.research.testrule.corpus.CorpusUiState
import dev.nightjar.mast.research.testrule.corpus.ImportState
import dev.nightjar.mast.research.testrule.corpus.LabelProblem
import dev.nightjar.mast.research.testrule.corpus.LabelProblemKind
import dev.nightjar.mast.research.testrule.corpus.RunState
import dev.nightjar.mast.research.testrule.corpus.ZipProblemKind
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.research.ui.ResearchTile
import dev.nightjar.mast.ui.design.component.kit.NjChip
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R
import java.util.Locale

/** The MIME types that the import picker offers. Some file managers label a zip as binary. */
private val ZIP_TYPES = arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")

/** The most label problems listed; the rest are counted in the last line. */
private const val PROBLEMS_SHOWN = 20

/** The Corpus tab: import, traces, analyzer choice, the run, the results table and the export. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CorpusTab(
    state: CorpusUiState,
    onImport: (Uri) -> Unit,
    onToggle: (String) -> Unit,
    onRun: () -> Unit,
    onExport: () -> Unit,
    onExportHandled: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var shareFailed by rememberSaveable { mutableStateOf(false) }
    val shareTitle = stringResource(R.string.testrule_corpus_share_title)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImport(uri)
    }
    LaunchedEffect(state.export) {
        val json = state.export ?: return@LaunchedEffect
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/json")
            .putExtra(Intent.EXTRA_TEXT, json)
            .putExtra(Intent.EXTRA_SUBJECT, shareTitle)
        shareFailed = try {
            context.startActivity(Intent.createChooser(send, shareTitle).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            false
        } catch (e: ActivityNotFoundException) {
            true
        } catch (e: SecurityException) {
            true
        }
        onExportHandled()
    }

    if (state.availability == CorpusAvailability.NOT_AVAILABLE) {
        Notice(stringResource(R.string.testrule_corpus_not_available))
        return
    }
    ImportResult(state.import, onDismiss)
    RunResult(state.run, onDismiss)
    if (shareFailed) ResultCard(stringResource(R.string.testrule_corpus_share_failed)) { shareFailed = false }

    Notice(stringResource(R.string.testrule_corpus_import_help))
    NjButton(
        text = stringResource(R.string.testrule_corpus_import),
        onClick = { runCatching { picker.launch(ZIP_TYPES) } },
        style = NjButtonStyle.Tonal,
        icon = "add",
        enabled = state.availability == CorpusAvailability.READY && state.import != ImportState.Working,
        modifier = Modifier.fillMaxWidth(),
    )

    NjSectionLabel(title = stringResource(R.string.testrule_corpus_traces))
    if (state.traces.isEmpty()) {
        Notice(stringResource(R.string.testrule_corpus_no_traces))
    } else {
        NjGroupedList(items = state.traces) { trace ->
            val attacks = trace.labels.count { it.attack }
            NjRow(
                title = trace.name,
                sub = stringResource(
                    R.string.testrule_corpus_trace_sub,
                    trace.origin.key,
                    attacks,
                    trace.labels.size - attacks,
                ),
                lead = { NjRowLead(icon = "description") },
            )
        }
    }

    NjSectionLabel(title = stringResource(R.string.testrule_corpus_analyzers))
    if (!state.runnerAvailable) {
        Notice(stringResource(R.string.testrule_corpus_no_runner))
    } else {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
            verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        ) {
            state.analyzers.forEach { version ->
                NjChip(
                    label = version.key,
                    selected = version.key in state.selected,
                    onClick = { onToggle(version.key) },
                )
            }
        }
        NjButton(
            text = stringResource(R.string.testrule_corpus_run),
            onClick = onRun,
            icon = "replay",
            enabled = state.canRun,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    NjSectionLabel(
        title = stringResource(R.string.testrule_corpus_results),
        linkLabel = if (state.canExport) stringResource(R.string.testrule_corpus_export) else null,
        onLink = if (state.canExport) onExport else null,
    )
    val run = state.lastRun
    if (run == null || run.scores.isEmpty()) {
        Notice(stringResource(R.string.testrule_corpus_no_results))
    } else {
        ResultsTable(run.scores)
    }
}

@Composable
private fun ResultsTable(scores: List<CorpusScore>) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val none = stringResource(R.string.testrule_corpus_no_value)
    ResearchTile {
        Row(modifier = Modifier.fillMaxWidth()) {
            HeaderCell(stringResource(R.string.testrule_corpus_col_analyzer), Modifier.weight(1f))
            HeaderCell(stringResource(R.string.testrule_corpus_col_precision), Modifier.width(COLUMN))
            HeaderCell(stringResource(R.string.testrule_corpus_col_recall), Modifier.width(COLUMN))
        }
        scores.forEach { score ->
            val precision = ratio(score.precision) ?: none
            val recall = ratio(score.recall) ?: none
            val counts = stringResource(R.string.testrule_corpus_counts, score.tp, score.fp, score.fn)
            val name = "${score.analyzerId}@${score.analyzerVersion}"
            val spoken = stringResource(R.string.testrule_corpus_row_spoken, name, precision, recall, counts)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(top = NjMastTheme.spacing.s)
                    .clearAndSetSemantics { contentDescription = spoken },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(name, style = type.rowTitle, color = colors.text1)
                    Text(counts, style = type.rowSub, color = colors.text2)
                }
                Text(precision, style = type.body, color = colors.text1, modifier = Modifier.width(COLUMN))
                Text(recall, style = type.body, color = colors.text1, modifier = Modifier.width(COLUMN))
            }
        }
    }
}

private val COLUMN = 80.dp

@Composable
private fun HeaderCell(text: String, modifier: Modifier) {
    Text(text, style = NjMastTheme.type.sub, color = NjMastTheme.colors.text2, modifier = modifier)
}

private fun ratio(value: Double?): String? =
    value?.takeIf { it.isFinite() }?.let { String.format(Locale.getDefault(), "%.2f", it) }

@Composable
private fun ImportResult(import: ImportState, onDismiss: () -> Unit) {
    when (import) {
        ImportState.Idle -> Unit
        ImportState.Working -> ResultCard(stringResource(R.string.testrule_import_working), null)
        is ImportState.Done -> ResultCard(
            stringResource(R.string.testrule_import_done, import.name, import.attackLabels, import.benignLabels),
            onDismiss,
        )
        is ImportState.Duplicate ->
            ResultCard(stringResource(R.string.testrule_import_duplicate, import.name), onDismiss)
        ImportState.Failed -> ResultCard(stringResource(R.string.testrule_import_failed), onDismiss)
        is ImportState.Refused -> ResultCard(zipText(import.kind, import.detail.orEmpty()), onDismiss)
        is ImportState.BadLabels -> {
            val lines = import.problems.take(PROBLEMS_SHOWN).map { problemText(it) }
            val more = import.problems.size - lines.size
            val text = buildString {
                append(stringResource(R.string.testrule_import_bad_labels))
                lines.forEach { append('\n').append(it) }
                if (more > 0) append("\n+").append(more)
            }
            ResultCard(text, onDismiss)
        }
    }
}

@Composable
private fun RunResult(run: RunState, onDismiss: () -> Unit) {
    when (run) {
        RunState.Idle -> Unit
        is RunState.Running -> ResultCard(stringResource(R.string.testrule_corpus_running, run.done, run.total), null)
        is RunState.Finished -> ResultCard(
            buildString {
                append(stringResource(R.string.testrule_run_done))
                if (run.failedTraces.isNotEmpty()) {
                    append('\n').append(stringResource(R.string.testrule_run_broken, run.failedTraces.joinToString()))
                }
            },
            onDismiss,
        )
        is RunState.Failed -> ResultCard(
            buildString {
                append(stringResource(R.string.testrule_run_failed))
                if (run.failedTraces.isNotEmpty()) {
                    append('\n').append(stringResource(R.string.testrule_run_broken, run.failedTraces.joinToString()))
                }
            },
            onDismiss,
        )
    }
}

@Composable
private fun zipText(kind: ZipProblemKind, detail: String): String = when (kind) {
    ZipProblemKind.NOT_A_ZIP -> stringResource(R.string.testrule_zip_not_zip)
    ZipProblemKind.READ_FAILED -> stringResource(R.string.testrule_zip_read_failed)
    ZipProblemKind.TOO_LARGE -> stringResource(R.string.testrule_zip_too_large, detail)
    ZipProblemKind.TOO_MANY_ENTRIES -> stringResource(R.string.testrule_zip_too_many)
    ZipProblemKind.UNSAFE_NAME -> stringResource(R.string.testrule_zip_unsafe, detail)
    ZipProblemKind.NO_CAPTURE -> stringResource(R.string.testrule_zip_no_capture)
    ZipProblemKind.MORE_THAN_ONE_CAPTURE -> stringResource(R.string.testrule_zip_two_captures)
    ZipProblemKind.NO_LABELS -> stringResource(R.string.testrule_zip_no_labels)
    ZipProblemKind.MORE_THAN_ONE_LABELS -> stringResource(R.string.testrule_zip_two_labels)
    ZipProblemKind.EMPTY_CAPTURE -> stringResource(R.string.testrule_zip_empty_capture)
    ZipProblemKind.LABELS_NOT_TEXT -> stringResource(R.string.testrule_zip_labels_not_text)
    ZipProblemKind.UNEXPECTED_FILE -> stringResource(R.string.testrule_zip_unexpected, detail)
}

@Composable
private fun problemText(problem: LabelProblem): String {
    val detail = problem.detail.orEmpty()
    val reason = when (problem.kind) {
        LabelProblemKind.NOT_JSON -> stringResource(R.string.testrule_label_not_json, detail)
        LabelProblemKind.WRONG_SHAPE -> stringResource(R.string.testrule_label_shape)
        LabelProblemKind.UNKNOWN_ORIGIN -> stringResource(R.string.testrule_label_origin, detail)
        LabelProblemKind.NO_LABELS -> stringResource(R.string.testrule_label_none)
        LabelProblemKind.TOO_MANY_LABELS -> stringResource(R.string.testrule_label_too_many)
        LabelProblemKind.MISSING_FIELD -> stringResource(R.string.testrule_label_missing, detail)
        LabelProblemKind.WRONG_TYPE -> stringResource(R.string.testrule_label_type, detail)
        LabelProblemKind.NEGATIVE_TIME -> stringResource(R.string.testrule_label_negative, detail)
        LabelProblemKind.END_BEFORE_START -> stringResource(R.string.testrule_label_order)
        LabelProblemKind.BAD_SIGNAL_ID -> stringResource(R.string.testrule_label_signal, detail)
        LabelProblemKind.ATTACK_WITHOUT_SIGNAL -> stringResource(R.string.testrule_label_attack_signal)
        LabelProblemKind.UNKNOWN_FIELD -> stringResource(R.string.testrule_label_unknown_field, detail)
    }
    val index = problem.index
    return if (index == null) {
        stringResource(R.string.testrule_import_file_problem, reason)
    } else {
        stringResource(R.string.testrule_import_label_problem, index + 1, reason)
    }
}
