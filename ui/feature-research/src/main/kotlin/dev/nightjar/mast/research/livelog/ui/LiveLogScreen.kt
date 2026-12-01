package dev.nightjar.mast.research.livelog.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.unit.LayoutDirection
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
import dev.nightjar.mast.research.livelog.data.ConsoleSource
import dev.nightjar.mast.research.livelog.data.IdentifierMasker
import dev.nightjar.mast.research.livelog.data.RegexProblem
import dev.nightjar.mast.research.livelog.data.SliceFailure
import dev.nightjar.mast.research.livelog.data.SliceResult
import dev.nightjar.mast.research.nav.ResearchTool
import dev.nightjar.mast.research.nav.ResearchToolGroup
import dev.nightjar.mast.research.ui.ResearchFormat
import dev.nightjar.mast.research.ui.ResearchSwitchRow
import dev.nightjar.mast.research.ui.ResearchTopBar
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonRow
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjChip
import dev.nightjar.mast.ui.design.component.kit.NjDisclosure
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjSnackbarHost
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R
import java.time.ZoneId
import javax.inject.Inject

/** The live console with its view model. */
@Composable
fun LiveLogRoute(onBack: () -> Unit, viewModel: LiveLogViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LiveLogScreen(
        state = state,
        onBack = onBack,
        actions = LiveLogActions(
            onToggleSource = viewModel::toggleSource,
            onSim = viewModel::setSim,
            onText = viewModel::setText,
            onCode = viewModel::setCode,
            onRegex = viewModel::setRegex,
            onPaused = viewModel::setPaused,
            onShowIdentifiers = viewModel::setShowIdentifiers,
            onSave = viewModel::saveLastFiveMinutes,
            onSliceShown = viewModel::sliceShown,
        ),
    )
}

/** What the console controls do. */
data class LiveLogActions(
    val onToggleSource: (ConsoleSource) -> Unit,
    val onSim: (Int?) -> Unit,
    val onText: (String) -> Unit,
    val onCode: (String) -> Unit,
    val onRegex: (String) -> Unit,
    val onPaused: (Boolean) -> Unit,
    val onShowIdentifiers: (Boolean) -> Unit,
    val onSave: () -> Unit,
    val onSliceShown: () -> Unit,
)

/** The live console without a view model, for previews and tests. */
@Composable
fun LiveLogScreen(
    state: LiveLogUiState,
    onBack: () -> Unit,
    actions: LiveLogActions,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val colors = NjMastTheme.colors
    val snackbar = remember { SnackbarHostState() }
    val sliceText = sliceMessage(state.slice)
    LaunchedEffect(state.slice) {
        if (state.slice is SliceState.Done && sliceText != null) {
            snackbar.showSnackbar(sliceText)
            actions.onSliceShown()
        }
    }
    val subtitle = if (state.available) {
        stringResource(
            if (state.paused) R.string.research_livelog_status_paused else R.string.research_livelog_status_live,
            state.snapshot.lines.size,
            state.snapshot.stored,
        )
    } else {
        null
    }
    Box(modifier = Modifier.fillMaxSize().background(colors.bg)) {
        Column(modifier = Modifier.fillMaxSize()) {
            ResearchTopBar(
                title = stringResource(R.string.research_livelog_title),
                onBack = onBack,
                subtitle = subtitle,
                live = state.available && !state.paused,
            )
            if (!state.available) {
                NjEmptyLine(
                    text = stringResource(R.string.research_livelog_not_available),
                    modifier = Modifier.padding(horizontal = NjMastTheme.spacing.screenSide),
                )
                return@Column
            }
            Controls(state, actions)
            Lines(state, zone, Modifier.weight(1f))
        }
        NjSnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Controls(state: LiveLogUiState, actions: LiveLogActions) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    var showFilters by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = Modifier.padding(horizontal = NjMastTheme.spacing.screenSide),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        // The chips wrap to the next line, so none is cut off at a large font size.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
            verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        ) {
            ConsoleSource.entries.forEach { source ->
                NjChip(
                    label = stringResource(sourceLabel(source)),
                    selected = source in state.filter.sources,
                    onClick = { actions.onToggleSource(source) },
                    icon = if (source in state.filter.sources) "check" else null,
                )
            }
        }
        NjButtonRow {
            NjButton(
                text = stringResource(if (state.paused) R.string.research_livelog_resume else R.string.research_livelog_pause),
                onClick = { actions.onPaused(!state.paused) },
                style = NjButtonStyle.Outlined,
                icon = if (state.paused) "replay" else "pause",
            )
            NjButton(
                text = stringResource(R.string.research_livelog_save),
                onClick = actions.onSave,
                style = NjButtonStyle.Tonal,
                icon = "save",
                enabled = state.canSlice && state.slice != SliceState.Saving,
            )
        }
        if (!state.canSlice) {
            Text(stringResource(R.string.research_livelog_save_not_available), style = type.rowSub, color = colors.text3)
        }
        ResearchSwitchRow(
            title = stringResource(R.string.research_livelog_show_ids),
            sub = stringResource(R.string.research_livelog_show_ids_sub),
            checked = state.showIdentifiers,
            onChange = actions.onShowIdentifiers,
        )
        NjDisclosure(
            summary = stringResource(R.string.research_livelog_filters),
            sub = stringResource(R.string.research_livelog_filters_sub),
            expanded = showFilters,
            onExpandedChange = { showFilters = it },
        ) {
            Filters(state, actions)
        }
    }
}

@Composable
private fun Filters(state: LiveLogUiState, actions: LiveLogActions) {
    var code by rememberSaveable { mutableStateOf("") }
    val sims = listOf<Int?>(null, 0, 1)
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSegmented(
            segments = listOf(
                NjSegment(stringResource(R.string.research_livelog_sim_all)),
                NjSegment(stringResource(R.string.research_livelog_sim, 1)),
                NjSegment(stringResource(R.string.research_livelog_sim, 2)),
            ),
            selectedIndex = sims.indexOf(state.filter.sim).coerceAtLeast(0),
            onSelect = { index -> actions.onSim(sims.getOrNull(index)) },
        )
        ResearchTextField(
            value = state.filter.text,
            onValueChange = actions.onText,
            label = stringResource(R.string.research_livelog_text),
        )
        ResearchTextField(
            value = code,
            onValueChange = {
                code = it.take(LiveLogViewModel.MAX_INPUT)
                actions.onCode(code)
            },
            label = stringResource(R.string.research_livelog_code),
            placeholder = "0xB0C0",
            mono = true,
        )
        ResearchTextField(
            value = state.filter.regex,
            onValueChange = actions.onRegex,
            label = stringResource(R.string.research_livelog_regex),
            mono = true,
            error = state.regexProblem != null,
            supporting = state.regexProblem?.let { problem ->
                stringResource(
                    when (problem) {
                        RegexProblem.INVALID -> R.string.research_livelog_regex_invalid
                        RegexProblem.TOO_SLOW -> R.string.research_livelog_regex_slow
                    },
                )
            },
        )
    }
}

@Composable
private fun Lines(state: LiveLogUiState, zone: ZoneId, modifier: Modifier) {
    val colors = NjMastTheme.colors
    val rows = state.snapshot.rows
    val list = rememberLazyListState()
    LaunchedEffect(state.snapshot, state.paused) {
        if (!state.paused && rows.isNotEmpty()) list.scrollToItem(rows.lastIndex)
    }
    if (rows.isEmpty()) {
        NjEmptyLine(
            text = stringResource(R.string.research_livelog_empty),
            modifier = modifier.padding(horizontal = NjMastTheme.spacing.screenSide, vertical = NjMastTheme.spacing.m),
        )
        return
    }
    // Log rows are machine text: time, source, message. They read left to right in every language.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        LazyColumn(
            state = list,
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = NjMastTheme.spacing.screenSide, vertical = NjMastTheme.spacing.s)
                .clip(NjMastTheme.shapes.card)
                .background(colors.surface1),
        ) {
            itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                LogRowItem(row, index > 0, state.showIdentifiers, zone)
            }
        }
    }
}

/**
 * One row: the time and a tag for the source on the first line, the message on the full width of
 * the second line. An event row shows the event name as the message and its backend and sequence
 * number muted under it. A run of identical lines shows once with its count.
 */
@Composable
private fun LogRowItem(row: LogRow, divider: Boolean, showIdentifiers: Boolean, zone: ZoneId) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val spacing = NjMastTheme.spacing
    val message = remember(row.key, row.message, showIdentifiers) {
        if (showIdentifiers) row.message else IdentifierMasker.mask(row.message)
    }
    val detail = remember(row.key, row.detail, showIdentifiers) {
        row.detail?.let { if (showIdentifiers) it else IdentifierMasker.mask(it) }
    }
    val time = remember(row.atMs, zone) { ResearchFormat.clockTenths(row.atMs, zone) }
    val sim = if (row.sim < 0) "-" else (row.sim + 1).toString()
    val source = stringResource(sourceLabel(row.source))
    val content = if (detail == null) message else "$message, $detail"
    val spoken = if (row.count > 1) {
        stringResource(R.string.research_livelog_line_spoken_repeat, time, sim, source, content, row.count)
    } else {
        stringResource(R.string.research_livelog_line_spoken, time, sim, source, content)
    }
    Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = spoken }) {
        if (divider) Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(colors.line))
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.m, vertical = spacing.s),
            verticalArrangement = Arrangement.spacedBy(spacing.xs),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.s),
            ) {
                Text(text = time, style = type.mono, color = colors.text3)
                NjTag(text = source)
                if (row.sim >= 0) NjTag(text = stringResource(R.string.research_livelog_sim, row.sim + 1))
                if (row.count > 1) {
                    Spacer(Modifier.weight(1f))
                    Text(text = stringResource(R.string.research_livelog_repeat, row.count), style = type.mono, color = colors.text2)
                }
            }
            // The event detail follows the message on the same line, muted.
            val line = remember(message, detail, colors.text3) {
                buildAnnotatedString {
                    append(message)
                    if (detail != null) {
                        append(" ")
                        withStyle(SpanStyle(color = colors.text3)) { append(detail) }
                    }
                }
            }
            Text(text = line, style = type.mono, color = colors.text1, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun sliceMessage(state: SliceState): String? = when (state) {
    is SliceState.Done -> when (val result = state.result) {
        is SliceResult.Saved -> stringResource(R.string.research_livelog_save_done, result.name)
        SliceResult.Empty -> stringResource(R.string.research_livelog_save_empty)
        is SliceResult.Failed -> stringResource(
            R.string.research_livelog_save_failed_reason,
            stringResource(failureReason(result.reason)),
        )
    }
    else -> null
}

private fun failureReason(reason: SliceFailure): Int = when (reason) {
    SliceFailure.RECORDER_OFF -> R.string.research_livelog_fail_recorder_off
    SliceFailure.RAW_LOG_UNAVAILABLE -> R.string.research_livelog_fail_raw_log
    SliceFailure.BUSY -> R.string.research_livelog_fail_busy
    SliceFailure.NOT_STARTED -> R.string.research_livelog_fail_not_started
    SliceFailure.TIMEOUT -> R.string.research_livelog_fail_timeout
    SliceFailure.NO_SLICE -> R.string.research_livelog_fail_no_slice
    SliceFailure.BRIDGE -> R.string.research_livelog_fail_bridge
    SliceFailure.FILE -> R.string.research_livelog_fail_file
    SliceFailure.STORE -> R.string.research_livelog_fail_store
    SliceFailure.UNKNOWN -> R.string.research_livelog_fail_unknown
    SliceFailure.NO_CONTROLLER -> R.string.research_livelog_fail_no_controller
}

private fun sourceLabel(source: ConsoleSource): Int = when (source) {
    ConsoleSource.F3 -> R.string.research_livelog_source_f3
    ConsoleSource.META -> R.string.research_livelog_source_meta
    ConsoleSource.QMI -> R.string.research_livelog_source_qmi
    ConsoleSource.EVENT -> R.string.research_livelog_source_event
}

/** The live console in the Research tools. */
internal class LiveLogTool @Inject constructor() : ResearchTool {
    override val id: String = "live-log"
    override val titleRes: Int = R.string.research_livelog_title
    override val summaryRes: Int = R.string.research_livelog_summary
    override val icon: String = "terminal"
    override val order: Int = 10
    override val group: ResearchToolGroup = ResearchToolGroup.OBSERVE
    override val route: ResearchRoute = ResearchRoute.LiveLog

    @Composable
    override fun Content(route: ResearchRoute, navigator: FeatureNavigator) {
        LiveLogRoute(onBack = navigator::back)
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class LiveLogToolModule {
    @Binds
    @IntoSet
    abstract fun tool(tool: LiveLogTool): ResearchTool
}
