package dev.nightjar.mast.research.replay.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.research.nav.ResearchTool
import dev.nightjar.mast.research.nav.ResearchToolGroup
import dev.nightjar.mast.research.replay.data.CaptureImport
import dev.nightjar.mast.research.replay.data.DiffRow
import dev.nightjar.mast.research.replay.data.ReplayDiff
import dev.nightjar.mast.research.replay.data.ReplayFinding
import dev.nightjar.mast.research.replay.data.ReplaySource
import dev.nightjar.mast.research.replay.data.ReplayTotals
import dev.nightjar.mast.research.replay.data.ReplayVerdict
import dev.nightjar.mast.research.replay.data.RunState
import dev.nightjar.mast.research.replay.data.VersionOrigin
import dev.nightjar.mast.research.replay.data.VersionResult
import dev.nightjar.mast.research.ui.ResearchFormat
import dev.nightjar.mast.research.ui.ResearchScaffold
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjChip
import dev.nightjar.mast.ui.design.component.kit.NjDisclosure
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R
import java.time.ZoneId
import javax.inject.Inject

/** The replay screen with its view model. */
@Composable
fun ReplayRoute(onBack: () -> Unit, viewModel: ReplayViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importFile(uri)
    }
    ReplayScreen(
        state = state,
        onBack = onBack,
        actions = ReplayActions(
            onKind = viewModel::setKind,
            onQuick = viewModel::setQuickRange,
            onRange = viewModel::setRange,
            onSim = viewModel::toggleSim,
            onPickFile = { picker.launch(arrayOf("application/octet-stream", "application/vnd.tcpdump.pcap", "*/*")) },
            onCapture = viewModel::selectCapture,
            onVersion = viewModel::toggleVersion,
            onCompare = viewModel::setCompare,
            onRun = viewModel::run,
            onCancel = viewModel::cancel,
            onClear = viewModel::clearResult,
        ),
    )
}

/** What the replay controls do. */
data class ReplayActions(
    val onKind: (SourceKind) -> Unit,
    val onQuick: (QuickRange) -> Unit,
    val onRange: (Long, Long) -> Unit,
    val onSim: (Int) -> Unit,
    val onPickFile: () -> Unit,
    val onCapture: (String) -> Unit,
    val onVersion: (String) -> Unit,
    val onCompare: (Int, Int) -> Unit,
    val onRun: () -> Unit,
    val onCancel: () -> Unit,
    val onClear: () -> Unit,
)

/** The replay screen without a view model, for previews and screenshot tests. */
@Composable
fun ReplayScreen(state: ReplayUiState, onBack: () -> Unit, actions: ReplayActions, zone: ZoneId = ZoneId.systemDefault()) {
    ResearchScaffold(
        title = stringResource(R.string.research_replay_title),
        onBack = onBack,
    ) {
        if (!state.runnerAvailable) {
            NjEmptyLine(stringResource(R.string.research_replay_not_available))
        }
        SourceSection(state, actions, zone)
        VersionSection(state, actions)
        RunSection(state, actions)
        ResultSection(state, actions, zone)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceSection(state: ReplayUiState, actions: ReplayActions, zone: ZoneId) {
    val form = state.form
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSegmented(
            segments = listOf(
                NjSegment(stringResource(R.string.research_replay_source_recorder)),
                NjSegment(stringResource(R.string.research_replay_source_file)),
            ),
            selectedIndex = SourceKind.entries.indexOf(form.kind),
            onSelect = { index -> SourceKind.entries.getOrNull(index)?.let(actions.onKind) },
        )
        when (form.kind) {
            SourceKind.RECORDER -> {
                // The range chips wrap, so the date chip is never cut off at the screen edge.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
                    verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
                ) {
                    QuickRange.entries.forEach { range ->
                        NjChip(label = stringResource(quickLabel(range)), selected = form.quick == range, onClick = { actions.onQuick(range) })
                    }
                    DateRangeChip(form, actions.onRange, zone)
                }
                NjSegmented(
                    segments = listOf(
                        NjSegment(stringResource(R.string.research_replay_sim_all)),
                        NjSegment(stringResource(R.string.research_replay_sim, 1)),
                        NjSegment(stringResource(R.string.research_replay_sim, 2)),
                    ),
                    selectedIndex = when {
                        form.sims.size == 1 && 0 in form.sims -> 1
                        form.sims.size == 1 && 1 in form.sims -> 2
                        else -> 0
                    },
                    onSelect = { index -> selectSim(form.sims, index, actions.onSim) },
                )
            }
            SourceKind.FILE -> FileSource(state, actions)
        }
    }
}

/** One SIM choice at a time: the view model toggles, so this turns the set into the one wanted SIM. */
private fun selectSim(current: Set<Int>, index: Int, toggle: (Int) -> Unit) {
    val wanted = if (index == 0) null else index - 1
    current.filter { it != wanted }.forEach(toggle)
    if (wanted != null && wanted !in current) toggle(wanted)
}

@Composable
private fun FileSource(state: ReplayUiState, actions: ReplayActions) {
    val form = state.form
    if (!state.canDecodeFiles) {
        NjEmptyLine(stringResource(R.string.research_replay_file_needs_bridge))
    }
    NjButton(
        text = stringResource(R.string.research_replay_open_file),
        onClick = actions.onPickFile,
        enabled = state.canDecodeFiles && form.import != ImportState.Importing,
        style = NjButtonStyle.Tonal,
        icon = "description",
        modifier = Modifier.fillMaxWidth(),
    )
    when (val import = form.import) {
        ImportState.Importing -> NjEmptyLine(stringResource(R.string.research_replay_importing))
        is ImportState.Failed -> NjEmptyLine(
            stringResource(
                when (import.result) {
                    CaptureImport.UnknownFormat -> R.string.research_replay_import_unknown
                    CaptureImport.TooLarge -> R.string.research_replay_import_too_large
                    else -> R.string.research_replay_import_failed
                },
            ),
        )
        ImportState.Idle -> Unit
    }
    if (state.captures.isEmpty()) {
        if (form.import == ImportState.Idle) NjEmptyLine(stringResource(R.string.research_replay_no_files))
    } else {
        NjGroupedList(items = state.captures) { capture ->
            val selected = capture.id == form.captureId
            NjRow(
                title = capture.displayName,
                sub = stringResource(
                    R.string.research_replay_capture_sub,
                    capture.format.name,
                    ResearchFormat.bytes(capture.bytes),
                    capture.sha256.take(HASH_CHARS),
                ),
                lead = { NjRowLead(icon = if (selected) "radio_button_checked" else "radio_button_unchecked") },
                onClick = { actions.onCapture(capture.id) },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateRangeChip(form: ReplayForm, onRange: (Long, Long) -> Unit, zone: ZoneId) {
    var open by rememberSaveable { mutableStateOf(false) }
    val custom = form.quick == null && form.fromMs != null && form.toMs != null
    val label = if (custom) {
        stringResource(
            R.string.research_replay_range_custom,
            ResearchFormat.day(form.fromMs ?: 0, zone),
            ResearchFormat.day(form.toMs ?: 0, zone),
        )
    } else {
        stringResource(R.string.research_replay_range_pick)
    }
    NjChip(label = label, selected = custom, onClick = { open = true }, icon = "calendar_month")
    if (open) {
        val picker = rememberDateRangePickerState()
        DatePickerDialog(
            onDismissRequest = { open = false },
            confirmButton = {
                TextButton(onClick = {
                    val start = picker.selectedStartDateMillis
                    val end = picker.selectedEndDateMillis ?: start
                    if (start != null && end != null) onRange(start, end + DAY_MS - 1)
                    open = false
                }) { Text(stringResource(R.string.research_replay_range_ok)) }
            },
            dismissButton = {
                TextButton(onClick = { open = false }) { Text(stringResource(R.string.research_replay_range_cancel)) }
            },
        ) {
            DateRangePicker(state = picker, modifier = Modifier.height(PICKER_HEIGHT))
        }
    }
}

@Composable
private fun VersionSection(state: ReplayUiState, actions: ReplayActions) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.research_replay_versions),
            aside = stringResource(R.string.research_replay_versions_hint, state.form.selected.size),
        )
        when {
            !state.catalogAvailable -> NjEmptyLine(stringResource(R.string.research_replay_versions_not_available))
            state.loading -> NjEmptyLine(stringResource(R.string.research_replay_loading))
            state.versions.isEmpty() -> NjEmptyLine(stringResource(R.string.research_replay_versions_none))
            else -> NjGroupedList(items = state.versions) { version ->
                val selected = version.key in state.form.selected
                NjRow(
                    title = version.title,
                    sub = stringResource(originLabel(version.origin)),
                    lead = { NjRowLead(icon = if (selected) "check_box" else "check_box_outline_blank") },
                    onClick = { actions.onVersion(version.key) },
                )
            }
        }
    }
}

@Composable
private fun RunSection(state: ReplayUiState, actions: ReplayActions) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    when (val run = state.run) {
        is RunState.Running -> Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
            val percent = (run.fraction * PERCENT).toInt()
            Text(stringResource(R.string.research_replay_running, percent), style = type.rowSub, color = colors.text2)
            LinearProgressIndicator(
                progress = { run.fraction },
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "$percent%" },
                color = colors.primary,
                trackColor = colors.surface3,
            )
            NjButton(
                text = stringResource(R.string.research_replay_cancel),
                onClick = actions.onCancel,
                style = NjButtonStyle.Tonal,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        else -> NjButton(
            text = stringResource(R.string.research_replay_run),
            onClick = actions.onRun,
            enabled = state.canRun,
            icon = "replay",
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ResultSection(state: ReplayUiState, actions: ReplayActions, zone: ZoneId) {
    // The result is below the detector list. When a run ends, the screen moves to it, so the end of
    // a run is visible from the Start button.
    val requester = remember { BringIntoViewRequester() }
    val ended = state.run.let { it is RunState.Done || it is RunState.Failed || it is RunState.Cancelled }
    LaunchedEffect(state.run) {
        if (ended) requester.bringIntoView()
    }
    if (!ended) return
    Column(modifier = Modifier.bringIntoViewRequester(requester)) {
        ResultBody(state, actions, zone)
    }
}

@Composable
private fun ResultBody(state: ReplayUiState, actions: ReplayActions, zone: ZoneId) {
    when (val run = state.run) {
        is RunState.Failed -> NjEmptyLine(stringResource(ReplayFailureText.of(run.reason, run.decodeError)))
        is RunState.Cancelled -> NjEmptyLine(stringResource(R.string.research_replay_cancelled))
        is RunState.Done -> Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
            NjSectionLabel(
                title = stringResource(R.string.research_replay_results),
                linkLabel = stringResource(R.string.research_replay_clear),
                onLink = actions.onClear,
            )
            Text(
                text = pluralStringResource(R.plurals.research_replay_done, run.results.size, run.results.size),
                style = NjMastTheme.type.rowSub,
                color = NjMastTheme.colors.text2,
            )
            TotalsBlock(run.totals, run.request.source, zone, hasFindings = run.results.any { it.findings.isNotEmpty() })
            val range = timeRange(run.results)
            run.results.forEach { result -> ResultTile(result, range) }
            // A diff compares two results of one detector. Results of different detectors have no diff.
            val same = run.results.groupBy { it.version.analyzerId }.values.firstOrNull { it.size >= 2 }
            if (same != null) DiffSection(same, state.form, actions, zone)
        }
        else -> Unit
    }
}

@Composable
private fun TotalsBlock(totals: ReplayTotals, source: ReplaySource, zone: ZoneId, hasFindings: Boolean) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
        Text(
            stringResource(R.string.research_replay_totals, totals.eventsRead, totals.eventsReplayed),
            style = type.rowSub,
            color = colors.text2,
        )
        val from = totals.fromMs
        val to = totals.toMs
        if (from != null && to != null) {
            Text(
                stringResource(
                    R.string.research_replay_totals_range,
                    // A range from time 0 is all the recorded data: a start in 1970 says nothing.
                    if (from <= 0L) {
                        stringResource(R.string.research_replay_range_all)
                    } else {
                        stringResource(
                            R.string.research_replay_range_custom,
                            ResearchFormat.weekdayAndClock(from, zone),
                            ResearchFormat.weekdayAndClock(to, zone),
                        )
                    },
                ),
                style = type.rowSub,
                color = colors.text2,
            )
        }
        if (totals.eventsUndecodable > 0) {
            Text(
                stringResource(R.string.research_replay_totals_undecodable, totals.eventsUndecodable),
                style = type.rowSub,
                color = colors.text2,
            )
        }
        val none = when {
            // Findings prove input, so an empty count (a runner that gives no totals) says nothing.
            totals.eventsReplayed > 0 || hasFindings -> null
            totals.eventsUndecodable > 0 -> stringResource(R.string.research_replay_totals_none_read, totals.eventsUndecodable)
            source is ReplaySource.File -> stringResource(R.string.research_replay_totals_none_file)
            else -> stringResource(R.string.research_replay_totals_none_recorded)
        }
        none?.let { Text(it, style = type.rowSub, color = colors.text1) }
        when {
            totals.saveFailed -> Text(stringResource(R.string.research_replay_save_failed), style = type.rowSub, color = colors.text2)
            totals.runId != null -> Text(stringResource(R.string.research_replay_saved), style = type.rowSub, color = colors.text3)
        }
    }
}

@Composable
private fun ResultTile(result: VersionResult, range: LongRange?) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val counts = result.verdictCounts()
    val summary = stringResource(
        R.string.research_replay_counts,
        counts[ReplayVerdict.LIKELY] ?: 0,
        counts[ReplayVerdict.WORTH_A_LOOK] ?: 0,
        counts[ReplayVerdict.INFO] ?: 0,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.tile)
            .background(colors.surface1)
            .padding(NjMastTheme.spacing.m),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                result.version.title,
                style = type.rowTitle,
                color = colors.text1,
            )
            Text(
                pluralStringResource(R.plurals.research_replay_findings, result.findings.size, result.findings.size),
                style = type.rowSub,
                color = colors.text2,
            )
        }
        Text(stringResource(originLabel(result.version.origin)), style = type.rowSub, color = colors.text3)
        result.inputEvents?.let { input ->
            Text(
                text = if (input == 0L) {
                    stringResource(R.string.research_replay_input_none)
                } else {
                    pluralStringResource(R.plurals.research_replay_input, input.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), input.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                },
                style = type.rowSub,
                color = colors.text2,
            )
        }
        FindingStrip(result.findings, range, summary)
        Text(summary, style = type.rowSub, color = colors.text2)
    }
}

/** Ticks for the findings over the run time span, in the neutral chart colour. */
@Composable
private fun FindingStrip(findings: List<ReplayFinding>, range: LongRange?, summary: String) {
    val colors = NjMastTheme.colors
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(STRIP_HEIGHT)
            .semantics { contentDescription = summary },
    ) {
        drawLine(colors.line, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), strokeWidth = 1.dp.toPx())
        if (range == null) return@Canvas
        val span = (range.last - range.first).coerceAtLeast(1)
        findings.forEach { finding ->
            val x = (finding.atMs - range.first).toFloat() / span * size.width
            drawLine(colors.chartNeutral, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
        }
    }
}

@Composable
private fun DiffSection(results: List<VersionResult>, form: ReplayForm, actions: ReplayActions, zone: ZoneId) {
    val a = results.getOrNull(form.compareA) ?: results[0]
    val b = results.getOrNull(form.compareB)?.takeIf { it !== a } ?: results.first { it !== a }
    val rows = ReplayDiff.of(a, b)
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.research_replay_diff, results.indexOfFirst { it === a } + 1, results.indexOfFirst { it === b } + 1))
        if (results.size > 2) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
            ) {
                results.indices.forEach { i ->
                    results.indices.filter { it > i }.forEach { j ->
                        NjChip(
                            label = "${i + 1} · ${j + 1}",
                            selected = form.compareA == i && form.compareB == j,
                            onClick = { actions.onCompare(i, j) },
                        )
                    }
                }
            }
        }
        if (rows.isEmpty()) {
            NjEmptyLine(stringResource(R.string.research_replay_diff_none))
        }
        rows.forEach { row -> DiffRowItem(row, zone) }
    }
}

@Composable
private fun DiffRowItem(row: DiffRow, zone: ZoneId) {
    var open by rememberSaveable(row.key) { mutableStateOf(false) }
    val (finding, label) = when (row) {
        is DiffRow.OnlyA -> row.finding to stringResource(R.string.research_replay_only_a)
        is DiffRow.OnlyB -> row.finding to stringResource(R.string.research_replay_only_b)
        is DiffRow.VerdictChanged -> row.b to stringResource(
            R.string.research_replay_changed,
            stringResource(verdictLabel(row.a.verdict)),
            stringResource(verdictLabel(row.b.verdict)),
        )
    }
    NjDisclosure(
        summary = "${finding.title} · $label · ${ResearchFormat.weekdayAndClock(finding.atMs, zone)}",
        expanded = open,
        onExpandedChange = { open = it },
    ) {
        if (finding.evidence.isEmpty()) {
            Text(stringResource(R.string.research_replay_no_evidence), style = NjMastTheme.type.rowSub, color = NjMastTheme.colors.text3)
        }
        finding.evidence.forEach { ref ->
            Text(ref, style = NjMastTheme.type.mono, color = NjMastTheme.colors.text2)
        }
    }
}

private fun timeRange(results: List<VersionResult>): LongRange? {
    val times = results.flatMap { r -> r.findings.map { it.atMs } }
    val min = times.minOrNull() ?: return null
    val max = times.maxOrNull() ?: return null
    return min..max
}

private fun quickLabel(range: QuickRange): Int = when (range) {
    QuickRange.HOUR -> R.string.research_replay_range_hour
    QuickRange.DAY -> R.string.research_replay_range_day
    QuickRange.WEEK -> R.string.research_replay_range_week
    QuickRange.ALL -> R.string.research_replay_range_all
}

private fun originLabel(origin: VersionOrigin): Int = when (origin) {
    VersionOrigin.BUNDLED -> R.string.research_replay_origin_bundled
    VersionOrigin.PREVIOUS -> R.string.research_replay_origin_previous
    VersionOrigin.PLUGIN -> R.string.research_replay_origin_plugin
}

private fun verdictLabel(verdict: ReplayVerdict): Int = when (verdict) {
    ReplayVerdict.LIKELY -> R.string.research_replay_verdict_likely
    ReplayVerdict.WORTH_A_LOOK -> R.string.research_replay_verdict_worth
    ReplayVerdict.INFO -> R.string.research_replay_verdict_info
}

private const val DAY_MS = 24L * 60 * 60 * 1000
private const val PERCENT = 100
private const val HASH_CHARS = 12
private val STRIP_HEIGHT = 24.dp
private val PICKER_HEIGHT = 480.dp

/** The replay tool in the Research tools. */
internal class ReplayTool @Inject constructor() : ResearchTool {
    override val id: String = "replay"
    override val titleRes: Int = R.string.research_replay_title
    override val summaryRes: Int = R.string.research_replay_summary
    override val icon: String = "replay"
    override val order: Int = 20
    override val group: ResearchToolGroup = ResearchToolGroup.ANALYSE
    override val route: ResearchRoute = ResearchRoute.Replay

    @Composable
    override fun Content(route: ResearchRoute, navigator: FeatureNavigator) {
        ReplayRoute(onBack = navigator::back)
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class ReplayToolModule {
    @Binds
    @IntoSet
    abstract fun tool(tool: ReplayTool): ResearchTool
}
