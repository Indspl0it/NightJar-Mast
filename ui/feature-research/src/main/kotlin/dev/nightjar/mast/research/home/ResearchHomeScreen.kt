package dev.nightjar.mast.research.home

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.research.nav.ResearchTool
import dev.nightjar.mast.research.nav.ResearchToolGroup
import dev.nightjar.mast.research.testrule.ui.TestRuleTab
import dev.nightjar.mast.research.ui.ResearchFormat
import dev.nightjar.mast.research.ui.ResearchScaffold
import dev.nightjar.mast.research.ui.ResearchStat
import dev.nightjar.mast.research.ui.ResearchStats
import dev.nightjar.mast.ui.design.component.kit.NjBadgeTone
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjHeaderCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjSwitch
import dev.nightjar.mast.ui.design.component.kit.NjTopBarAction
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R
import java.time.ZoneId
import kotlin.reflect.KClass

/**
 * One entry of the Research home. The entries fix the rows. A contributed tool makes a row open.
 * An entry without a tool shows "Not in this build" and does nothing.
 *
 * @property tab The tab of the Rule test screen that the row opens on, or null.
 */
data class HomeEntry(
    val key: String,
    @StringRes val titleRes: Int,
    @StringRes val summaryRes: Int,
    val icon: String,
    val group: ResearchToolGroup,
    val routeType: KClass<out ResearchRoute>?,
    val tab: TestRuleTab? = null,
)

/** An entry with the tool that opens it, or null when no tool is in this build. */
data class HomeItem(val entry: HomeEntry, val tool: ResearchTool?)

/** The fixed rows of the Research home, in screen order. */
val HOME_ENTRIES: List<HomeEntry> = listOf(
    HomeEntry("live-log", R.string.research_home_live_log, R.string.research_home_live_log_sub, "subject", ResearchToolGroup.OBSERVE, ResearchRoute.LiveLog::class),
    HomeEntry("captures", R.string.research_home_captures, R.string.research_home_captures_sub, "save", ResearchToolGroup.CAPTURE, ResearchRoute.Capture::class),
    HomeEntry("export", R.string.research_home_export, R.string.research_home_export_sub, "ios_share", ResearchToolGroup.CAPTURE, ResearchRoute.Capture::class),
    HomeEntry("replay", R.string.research_home_replay, R.string.research_home_replay_sub, "replay", ResearchToolGroup.ANALYSE, ResearchRoute.Replay::class),
    HomeEntry("test-rule", R.string.research_home_test_rule, R.string.research_home_test_rule_sub, "rule", ResearchToolGroup.ANALYSE, ResearchRoute.TestRule::class, TestRuleTab.CORPUS),
    HomeEntry("plugins", R.string.research_home_plugins, R.string.research_home_plugins_sub, "extension", ResearchToolGroup.ANALYSE, ResearchRoute.TestRule::class, TestRuleTab.PLUGINS),
    HomeEntry("probe", R.string.research_home_probe, R.string.research_home_probe_sub, "radar", ResearchToolGroup.MODEM, ResearchRoute.ProbeWizard::class),
    HomeEntry("log-masks", R.string.research_home_log_masks, R.string.research_home_log_masks_sub, "tune", ResearchToolGroup.MODEM, ResearchRoute.LogMasks::class),
    HomeEntry("nv", R.string.research_home_nv, R.string.research_home_nv_sub, "folder_open", ResearchToolGroup.MODEM, ResearchRoute.NvExplorer::class),
    HomeEntry("qmi", R.string.research_home_qmi, R.string.research_home_qmi_sub, "code", ResearchToolGroup.MODEM, ResearchRoute.QmiConsole::class),
)

/**
 * Joins the fixed entries with the tools. A tool matches an entry by route type; two entries can share
 * one tool. A tool that matches no entry and wants a row is added at the end of its group.
 */
fun homeItems(tools: List<ResearchTool>): List<HomeItem> {
    val fixed = HOME_ENTRIES.map { entry -> HomeItem(entry, tools.firstOrNull { it.route::class == entry.routeType }) }
    val matched = fixed.mapNotNullTo(HashSet()) { it.tool?.id }
    val extra = tools.filter { it.showOnHome && it.id !in matched }.map { tool ->
        HomeItem(HomeEntry(tool.id, tool.titleRes, tool.summaryRes, tool.icon, tool.group, tool.route::class), tool)
    }
    return (fixed + extra).sortedBy { it.entry.group }
}

/** The Research home with its view model. */
@Composable
fun ResearchHomeRoute(tools: List<ResearchTool>, navigator: FeatureNavigator, viewModel: ResearchHomeViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val items = remember(tools) { homeItems(tools) }
    ResearchHomeScreen(
        state = state,
        items = items,
        onSettings = { navigator.navigate(Route.Settings) },
        onMode = { on -> if (on) viewModel.enableResearchMode() else viewModel.disableResearchMode() },
        onWindow = viewModel::selectWindow,
        onOpen = { item ->
            val tool = item.tool
            if (state.researchMode && tool != null) {
                item.entry.tab?.let(viewModel::requestTab)
                navigator.navigate(tool.route)
            }
        },
    )
}

/** The Research home without a view model, for previews and tests. */
@Composable
fun ResearchHomeScreen(
    state: ResearchHomeUiState,
    items: List<HomeItem>,
    onSettings: () -> Unit,
    onMode: (Boolean) -> Unit,
    onWindow: (RateWindow) -> Unit,
    onOpen: (HomeItem) -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    ResearchScaffold(
        title = stringResource(R.string.research_home_title),
        onBack = null,
        actions = listOf(NjTopBarAction("settings", stringResource(R.string.research_home_settings), onSettings)),
    ) {
        if (state.loading) {
            NjEmptyLine(stringResource(R.string.research_home_loading))
            return@ResearchScaffold
        }
        Text(
            text = stringResource(R.string.research_home_warning),
            style = NjMastTheme.type.rowSub,
            color = NjMastTheme.colors.text2,
        )
        ModeCard(state, onMode, zone)
        if (!state.researchMode) {
            Text(
                text = stringResource(R.string.research_home_hint),
                style = NjMastTheme.type.rowSub,
                color = NjMastTheme.colors.text2,
                modifier = Modifier.padding(horizontal = NjMastTheme.spacing.s, vertical = NjMastTheme.spacing.s),
            )
        } else {
            RateSection(state, onWindow, zone)
        }
        // With research mode off the tools show dimmed and do nothing: nothing to open until it is on.
        Column(modifier = Modifier.alpha(if (state.researchMode) 1f else OFF_ALPHA)) {
            ResearchToolGroup.entries.forEach { group ->
                val rows = items.filter { it.entry.group == group }
                if (rows.isNotEmpty()) {
                    NjSectionLabel(title = stringResource(groupLabel(group)), modifier = Modifier.padding(top = NjMastTheme.spacing.s))
                    NjGroupedList(items = rows) { item -> ToolRow(item, state, onOpen) }
                }
            }
        }
    }
}

@Composable
private fun ModeCard(state: ResearchHomeUiState, onMode: (Boolean) -> Unit, zone: ZoneId) {
    val offAt = state.turnsOffAtMs
    NjHeaderCard(
        title = stringResource(R.string.research_home_mode),
        icon = "science",
        tone = NjBadgeTone.Neutral,
        subLines = listOf(
            when {
                !state.researchMode -> stringResource(R.string.research_home_mode_off)
                offAt != null -> stringResource(R.string.research_home_mode_on, ResearchFormat.clock(offAt, zone))
                else -> stringResource(R.string.research_home_mode_on_plain)
            },
        ),
        trailing = {
            NjSwitch(
                checked = state.researchMode,
                onCheckedChange = onMode,
                contentDescription = stringResource(R.string.research_home_mode_switch),
            )
        },
    )
}

@Composable
private fun RateSection(state: ResearchHomeUiState, onWindow: (RateWindow) -> Unit, zone: ZoneId) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Column(
        modifier = Modifier.padding(top = NjMastTheme.spacing.m),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        NjSectionLabel(title = stringResource(R.string.research_home_rate_title))
        NjSegmented(
            segments = listOf(
                NjSegment(stringResource(R.string.research_home_rate_live)),
                NjSegment(stringResource(R.string.research_home_rate_day)),
            ),
            selectedIndex = RateWindow.entries.indexOf(state.window),
            onSelect = { index -> RateWindow.entries.getOrNull(index)?.let(onWindow) },
        )
        when (val chart = state.chart) {
            RateChart.NotAvailable -> NjEmptyLine(stringResource(R.string.research_home_rate_not_available))
            RateChart.Unknown -> NjEmptyLine(stringResource(R.string.research_home_rate_unknown))
            is RateChart.Known -> {
                val series = chart.series
                if (!series.hasData) {
                    NjEmptyLine(stringResource(R.string.research_home_rate_unknown))
                } else {
                    val unit = stringResource(R.string.research_home_rate_unit).trim()
                    ResearchStats(
                        listOf(
                            ResearchStat(series.nowPerSecond?.toString() ?: DASH, stringResource(R.string.research_home_rate_now), unit),
                            ResearchStat(series.averagePerSecond?.toString() ?: DASH, stringResource(R.string.research_home_rate_average), unit),
                            ResearchStat(series.peakPerSecond?.toString() ?: DASH, stringResource(R.string.research_home_rate_peak), unit),
                        ),
                    )
                    RateBars(totals = series.totals, summary = stringResource(R.string.research_home_rate_chart))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            text = series.startMs?.let { ResearchFormat.clock(it, zone) }.orEmpty(),
                            style = type.chartAxis,
                            color = colors.text3,
                        )
                        Text(text = stringResource(R.string.research_home_rate_axis_now), style = type.chartAxis, color = colors.text3)
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolRow(item: HomeItem, state: ResearchHomeUiState, onOpen: (HomeItem) -> Unit) {
    val tool = item.tool
    val open = state.researchMode && tool != null
    NjRow(
        title = stringResource(item.entry.titleRes),
        sub = if (tool != null) stringResource(item.entry.summaryRes) else stringResource(R.string.research_home_not_in_build),
        lead = { NjRowLead(icon = item.entry.icon) },
        end = if (state.researchMode) fact(item.entry.key, state) else null,
        showChevron = tool != null,
        onClick = if (open) ({ onOpen(item) }) else null,
    )
}

/** The short fact at the end of a row, or null when it is not known. */
@Composable
private fun fact(key: String, state: ResearchHomeUiState): String? {
    val facts = state.facts
    return when (key) {
        "live-log" -> (state.chart as? RateChart.Known)?.series?.nowPerSecond?.let { stringResource(R.string.research_home_fact_rate, it) }
        "captures" -> facts.captures?.toString()
        "test-rule" -> facts.traces?.let { pluralStringResource(R.plurals.research_home_fact_traces, it, it) }
        "plugins" -> facts.pluginsOn?.let { stringResource(R.string.research_home_fact_plugins_on, it) }
        "qmi" -> facts.qmiMessages?.let { pluralStringResource(R.plurals.research_home_fact_messages, it, it) }
        else -> null
    }
}

@StringRes
private fun groupLabel(group: ResearchToolGroup): Int = when (group) {
    ResearchToolGroup.OBSERVE -> R.string.research_home_group_observe
    ResearchToolGroup.CAPTURE -> R.string.research_home_group_capture
    ResearchToolGroup.ANALYSE -> R.string.research_home_group_analyse
    ResearchToolGroup.MODEM -> R.string.research_home_group_modem
}

private const val OFF_ALPHA = 0.4f
private const val DASH = "-"
