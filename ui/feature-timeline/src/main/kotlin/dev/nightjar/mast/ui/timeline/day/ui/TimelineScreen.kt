package dev.nightjar.mast.ui.timeline.day.ui

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.model.detection.IncidentCategory
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.ui.design.chart.core.ChartLegend
import dev.nightjar.mast.ui.design.chart.core.MiniBars
import dev.nightjar.mast.ui.design.chart.time.DayLadder
import dev.nightjar.mast.ui.design.chart.time.DayRows
import dev.nightjar.mast.ui.design.chart.time.MonthCalendar
import dev.nightjar.mast.ui.design.chart.time.SimShareRow
import dev.nightjar.mast.ui.design.component.evidence.EventGlyph
import dev.nightjar.mast.ui.design.component.evidence.EventRow
import dev.nightjar.mast.ui.design.component.kit.NjBanner
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjChip
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjIconButton
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.component.kit.NjTopBarAction
import dev.nightjar.mast.ui.design.component.verdict.MetricChart
import dev.nightjar.mast.ui.design.component.verdict.MetricTile
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.timeline.R
import dev.nightjar.mast.ui.timeline.day.vm.TimelineContent
import dev.nightjar.mast.ui.timeline.day.vm.TimelineControls
import dev.nightjar.mast.ui.timeline.day.vm.TimelineCounts
import dev.nightjar.mast.ui.timeline.day.vm.TimelineFilter
import dev.nightjar.mast.ui.timeline.day.vm.TimelineItem
import dev.nightjar.mast.ui.timeline.day.vm.TimelineRange
import dev.nightjar.mast.ui.timeline.day.vm.TimelineRow
import dev.nightjar.mast.ui.timeline.day.vm.TimelineScope
import dev.nightjar.mast.ui.timeline.day.vm.TileKind
import dev.nightjar.mast.ui.timeline.day.vm.TimelineTile
import dev.nightjar.mast.ui.timeline.day.vm.TimelineUiState
import dev.nightjar.mast.ui.timeline.day.vm.TimelineViewModel
import java.time.LocalDate
import java.util.Locale

/** What the screen does when the user acts. The route wires these to the view model and the navigator. */
class TimelineActions(
    val onRange: (TimelineRange) -> Unit = {},
    val onStep: (Int) -> Unit = {},
    val onDay: (LocalDate) -> Unit = {},
    val onFilter: (TimelineFilter) -> Unit = {},
    val onCategory: (IncidentCategory) -> Unit = {},
    val onClearScope: () -> Unit = {},
    val onIncident: (Long) -> Unit = {},
    val onCell: (String) -> Unit = {},
    val onChanges: () -> Unit = {},
    val onMonitoring: () -> Unit = {},
    val onExport: () -> Unit = {},
    val onSettings: () -> Unit = {},
)

/** The timeline tab, wired to its view model. */
@Composable
fun TimelineRoute(route: Route.Timeline, navigator: FeatureNavigator) {
    val vm: TimelineViewModel = hiltViewModel()
    LaunchedEffect(route) { vm.onRoute(route) }
    val state by vm.uiState.collectAsStateWithLifecycle()
    val actions = remember(vm, navigator) {
        TimelineActions(
            onRange = vm::selectRange,
            onStep = vm::step,
            onDay = vm::selectDay,
            onFilter = vm::selectFilter,
            onCategory = vm::selectCategory,
            onClearScope = vm::clearScope,
            onIncident = { navigator.navigate(Route.Incident(it)) },
            onCell = { navigator.navigate(Route.Cell(it)) },
            onChanges = { navigator.navigate(Route.ChangeLog) },
            onMonitoring = { navigator.navigate(Route.Monitoring) },
            onExport = { navigator.navigate(Route.ExportSheet(range = vm.exportRange())) },
            onSettings = { navigator.navigate(Route.Settings) },
        )
    }
    TimelineScreen(state = state, actions = actions)
}

/**
 * The timeline tab: the range (day, 7 days, 30 days), the stepper, the share of time on each network
 * with its chart, the stat tiles, the filters and the events, newest first.
 */
@Composable
fun TimelineScreen(
    state: TimelineUiState,
    actions: TimelineActions,
    modifier: Modifier = Modifier,
) {
    val spacing = NjMastTheme.spacing
    val resources = LocalResources.current
    val controls = state.controls
    // The list starts with one page. Another range, day, filter or scope starts it again.
    var shown by rememberSaveable(controls.range, controls.anchor, controls.filter, controls.scope, controls.category) {
        mutableIntStateOf(PAGE_ROWS)
    }
    Column(modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        NjTopBar(
            title = stringResource(R.string.timeline_title),
            actions = listOf(
                NjTopBarAction("ios_share", stringResource(R.string.timeline_action_export), actions.onExport),
                NjTopBarAction("settings", stringResource(R.string.timeline_action_settings), actions.onSettings),
            ),
        )
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide),
            verticalArrangement = Arrangement.spacedBy(spacing.m),
        ) {
            val ranges = TimelineRange.entries
            NjSegmented(
                segments = listOf(
                    NjSegment(stringResource(R.string.timeline_range_day)),
                    NjSegment(stringResource(R.string.timeline_range_week)),
                    NjSegment(stringResource(R.string.timeline_range_month)),
                ),
                selectedIndex = ranges.indexOf(controls.range),
                onSelect = { actions.onRange(ranges[it]) },
            )
            Stepper(state, actions)
            when (val content = state.content) {
                TimelineContent.Loading -> NjEmptyLine(stringResource(R.string.timeline_loading), icon = "hourglass_top")
                TimelineContent.Unavailable -> {
                    NjEmptyLine(stringResource(R.string.timeline_unavailable), icon = "cloud_off")
                    NjButton(
                        text = stringResource(R.string.timeline_unavailable_action),
                        onClick = actions.onMonitoring,
                        style = NjButtonStyle.Text,
                    )
                }
                is TimelineContent.Ready -> ReadyContent(
                    state = state,
                    ready = content,
                    actions = actions,
                    shown = shown,
                    onShowMore = { shown += PAGE_ROWS },
                    resources = resources,
                )
            }
        }
    }
}

@Composable
private fun Stepper(state: TimelineUiState, actions: TimelineActions) {
    val today = (state.content as? TimelineContent.Ready)?.today ?: state.window.to
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        NjIconButton(
            icon = "chevron_left",
            contentDescription = stringResource(R.string.timeline_step_earlier),
            onClick = { actions.onStep(-1) },
        )
        Text(
            text = windowLabel(state.window, today),
            style = NjMastTheme.type.rowTitle,
            color = NjMastTheme.colors.text1,
        )
        NjIconButton(
            icon = "chevron_right",
            contentDescription = stringResource(R.string.timeline_step_later),
            onClick = { actions.onStep(1) },
            enabled = state.window.canStepNext,
        )
    }
}

@Composable
private fun ReadyContent(
    state: TimelineUiState,
    ready: TimelineContent.Ready,
    actions: TimelineActions,
    shown: Int,
    onShowMore: () -> Unit,
    resources: Resources,
) {
    val spacing = NjMastTheme.spacing
    val range = state.controls.range
    RangeCard(state, ready, actions)
    Tiles(ready.tiles, range, resources)
    val scope = state.controls.scope
    if (scope.isNarrowed) {
        NjBanner(
            text = stringResource(R.string.timeline_scope_banner, scopeText(scope, resources)),
            icon = "tune",
            actionLabel = stringResource(R.string.timeline_scope_action),
            onAction = actions.onClearScope,
        )
    }
    Chips(state.controls, ready.counts, actions)
    // One list of event rows and Info rows. The Info rows sit under their day.
    val items = remember(ready) { ready.items() }
    if (items.isEmpty()) {
        EmptyList(state, ready, actions, resources)
    } else {
        EventList(state, ready, items, actions, shown, resources)
        if (shown < items.size) {
            NjButton(
                text = stringResource(R.string.timeline_show_more),
                onClick = onShowMore,
                style = NjButtonStyle.Secondary,
                modifier = Modifier.fillMaxWidth(),
            )
        } else if (ready.hiddenRows > 0) {
            Text(
                text = resources.getQuantityString(R.plurals.timeline_hidden_rows, ready.hiddenRows, ready.hiddenRows),
                style = NjMastTheme.type.rowSub,
                color = NjMastTheme.colors.text3,
                modifier = Modifier.padding(horizontal = spacing.s),
            )
        }
    }
}

@Composable
private fun RangeCard(state: TimelineUiState, ready: TimelineContent.Ready, actions: TimelineActions) {
    val resources = LocalResources.current
    val spacing = NjMastTheme.spacing
    val range = state.controls.range
    val locale = LocalConfiguration.current.locales[0]
    NjCard {
        Column(verticalArrangement = Arrangement.spacedBy(spacing.m)) {
            if (ready.sims.isEmpty()) {
                Text(
                    text = stringResource(R.string.timeline_no_network_data),
                    style = NjMastTheme.type.rowSub,
                    color = NjMastTheme.colors.text2,
                )
                return@Column
            }
            // One line for each SIM.
            val shares = remember(ready.shares) { ready.shares.map { networkShareOf(it) } }
            Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
                ready.shares.forEachIndexed { i, share ->
                    SimShareRow(
                        title = resources.getString(R.string.timeline_tile_sim, share.sim.index + 1),
                        carrier = share.sim.carrierName,
                        share = shares[i],
                    )
                }
            }
            when (range) {
                TimelineRange.DAY -> {
                    val data = remember(ready, state.window) { dayLadderData(ready, state.window, resources) }
                    DayLadder(data, Modifier.fillMaxWidth())
                }
                TimelineRange.WEEK -> WeekChart(ready, actions, locale)
                TimelineRange.MONTH -> {
                    val data = remember(ready, state.window) { monthData(ready, state.window) }
                    MonthCalendar(data, Modifier.fillMaxWidth(), onDayClick = actions.onDay)
                }
            }
            ChartLegend(rememberKeyItems(ready, range))
        }
    }
}

/** The 7-day chart. A tap on a day row opens that day. */
@Composable
private fun WeekChart(ready: TimelineContent.Ready, actions: TimelineActions, locale: Locale) {
    val data = remember(ready) { weekRowsData(ready, locale) }
    val days = remember(ready) { ready.days.asReversed().map { it.day } }
    val axisReserve = with(LocalDensity.current) { WEEK_AXIS_RESERVE.toPx() }
    var heightPx by remember { mutableIntStateOf(0) }
    Box(
        Modifier
            .fillMaxWidth()
            .onSizeChanged { heightPx = it.height }
            .pointerInput(days, axisReserve) {
                detectTapGestures { position ->
                    val row = weekRowAt(position.y, heightPx.toFloat(), days.size, axisReserve)
                    if (row != null) actions.onDay(days[row])
                }
            },
    ) {
        DayRows(data, Modifier.fillMaxWidth())
    }
}

@Composable
private fun Tiles(tiles: List<TimelineTile>, range: TimelineRange, resources: Resources) {
    if (tiles.isEmpty()) return
    val spacing = NjMastTheme.spacing
    val perRow = TWO_TILES
    Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
        tiles.chunked(perRow).forEach { line ->
            // Equal tiles: every tile of a row takes the height of the tallest one.
            Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(spacing.s)) {
                line.forEach { tile -> StatTile(tile, range, resources, Modifier.weight(1f).fillMaxHeight()) }
                repeat(perRow - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun StatTile(tile: TimelineTile, range: TimelineRange, resources: Resources, modifier: Modifier) {
    val text = tileText(tile, resources)
    val before = tile.previous
    // The 7-day tile compares with the week before. The month has no word for its comparison, so a note does.
    val note = listOfNotNull(
        tile.simIndex?.let { resources.getString(R.string.timeline_tile_sim, it + 1) },
        if (range == TimelineRange.MONTH && before != null) {
            resources.getString(R.string.timeline_tile_previous, tileValueText(before, tile.kind, resources))
        } else {
            null
        },
    ).reduceOrNull { a, b -> resources.getString(R.string.timeline_sub_join, a, b) }
    val chart = tile.series.takeIf { it.isNotEmpty() }?.let { series ->
        val peak = tileValueText(series.max(), tile.kind, resources)
        val summary = resources.getString(
            if (range == TimelineRange.DAY) R.string.timeline_tile_chart_hours else R.string.timeline_tile_chart_days,
            peak,
        )
        MetricChart(summary) { MiniBars(values = series, currentIndex = tile.currentIndex) }
    }
    MetricTile(
        label = tileLabel(tile, resources),
        value = text.value,
        unit = text.unit,
        trend = if (range == TimelineRange.WEEK) tileTrend(tile, resources) else null,
        note = note,
        chart = chart,
        chartAtEnd = true,
        modifier = modifier,
    )
}

/**
 * The chips of the list: All, Alerts and one for each category, each with the number of rows that it
 * shows. They wrap to the next line, so no label is cut. One chip is selected.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Chips(controls: TimelineControls, counts: TimelineCounts, actions: TimelineActions) {
    val spacing = NjMastTheme.spacing
    val noCategory = controls.category == null
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(spacing.s),
    ) {
        NjChip(
            label = stringResource(R.string.timeline_chip_count, stringResource(R.string.timeline_filter_all), counts.all),
            selected = noCategory && controls.filter == TimelineFilter.ALL,
            onClick = { actions.onFilter(TimelineFilter.ALL) },
        )
        NjChip(
            label = stringResource(
                R.string.timeline_chip_count,
                stringResource(R.string.timeline_filter_incidents),
                counts.alerts,
            ),
            selected = noCategory && controls.filter == TimelineFilter.INCIDENTS,
            onClick = { actions.onFilter(TimelineFilter.INCIDENTS) },
        )
        IncidentCategory.entries.forEach { category ->
            NjChip(
                label = stringResource(
                    R.string.timeline_chip_count,
                    stringResource(categoryLabelRes(category)),
                    counts.of(category),
                ),
                selected = controls.category == category,
                onClick = { actions.onCategory(category) },
            )
        }
    }
}

@Composable
private fun EventList(
    state: TimelineUiState,
    ready: TimelineContent.Ready,
    items: List<TimelineItem>,
    actions: TimelineActions,
    shown: Int,
    resources: Resources,
) {
    val context = LocalContext.current
    val range = state.controls.range
    val locale = LocalConfiguration.current.locales[0]
    val visible = items.take(shown)
    val item: @Composable (TimelineItem) -> Unit = { entry ->
        when (entry) {
            is TimelineItem.Event -> {
                val row = entry.row
                EventRow(
                    time = rowEnd(row, range, ready.zone, locale),
                    glyph = row.glyph(),
                    title = rowTitle(row, resources, featureTitle(context, ready.changeTitleKeys, row.change?.featureId)),
                    sub = rowSub(row, range, ready.zone, resources, locale),
                    onClick = clickOf(row, actions),
                )
            }
            is TimelineItem.Info -> {
                val info = entry.row
                EventRow(
                    time = infoEnd(info, range, ready.zone, locale),
                    glyph = EventGlyph.Plain,
                    title = infoTitle(info, resources),
                    sub = infoSub(info, ready.zone, resources, locale),
                    onClick = info.incidentId?.let { id -> { actions.onIncident(id) } },
                )
            }
        }
    }
    if (range != TimelineRange.WEEK) {
        NjGroupedList(visible) { item(it) }
        return
    }
    // The 7-day list (mockup "timeline 7 days"): one group per day under its header, newest day first.
    // The Info rows of a day sit in the group of that day, after its alerts.
    val groups = remember(visible) { groupByDay(visible) }
    Column {
        groups.forEach { (day, dayItems) ->
            NjSectionLabel(title = dayHeader(day, locale))
            NjGroupedList(dayItems) { item(it) }
        }
    }
}

/** What a tap on [row] opens. A fold of several events opens nothing. */
private fun clickOf(row: TimelineRow, actions: TimelineActions): (() -> Unit)? {
    val incident = row.incidentId
    if (incident != null) return { actions.onIncident(incident) }
    if (row.count > 1) return null
    val cell = row.cellKey
    return when {
        row.kind == TimelineEventKind.TOWER_CHANGE && cell != null -> {
            { actions.onCell(cell) }
        }
        row.kind == TimelineEventKind.NIGHTJAR_CHANGE -> actions.onChanges
        else -> null
    }
}

/**
 * The empty list (mockup "timeline empty"): one card with what is empty, one line of evidence, and
 * "Show all events" when a filter hides events.
 */
@Composable
private fun EmptyList(
    state: TimelineUiState,
    ready: TimelineContent.Ready,
    actions: TimelineActions,
    resources: Resources,
) {
    val filter = state.controls.filter
    val category = state.controls.category
    val spacing = NjMastTheme.spacing
    val sub = emptySub(ready, resources)
    NjCard {
        Column(verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
            Text(
                text = emptyText(filter, resources, category),
                style = NjMastTheme.type.rowTitle,
                color = NjMastTheme.colors.text1,
            )
            if (sub != null) {
                Text(text = sub, style = NjMastTheme.type.rowSub, color = NjMastTheme.colors.text2)
            }
            if (filter != TimelineFilter.ALL || category != null) {
                NjButton(
                    text = stringResource(R.string.timeline_empty_action),
                    onClick = { actions.onFilter(TimelineFilter.ALL) },
                    style = NjButtonStyle.Text,
                )
            }
        }
    }
}

/** The title of the empty list: what is empty. A [category] names the category. */
internal fun emptyText(filter: TimelineFilter, resources: Resources, category: IncidentCategory? = null): String {
    if (category != null) {
        return resources.getString(R.string.timeline_empty_category, resources.getString(categoryLabelRes(category)))
    }
    return resources.getString(
        when (filter) {
            TimelineFilter.ALL -> R.string.timeline_empty_all
            TimelineFilter.INCIDENTS -> R.string.timeline_empty_incidents
        },
    )
}

/**
 * The evidence line under the empty title, or null. "All time encrypted" shows with the encryption
 * state known for every shown SIM, no time without encryption and no new cell.
 */
internal fun emptySub(ready: TimelineContent.Ready, resources: Resources): String? {
    val newCells = ready.tiles.firstOrNull { it.kind == TileKind.NEW_CELLS }?.value ?: 0L
    val secure = ready.encryptionKnown && ready.notEncryptedMs == 0L && newCells == 0L
    return if (secure) resources.getString(R.string.timeline_empty_secure) else null
}

/** What the list is narrowed to, for the banner. */
internal fun scopeText(scope: TimelineScope, resources: Resources): String {
    val parts = listOfNotNull(
        scope.incidentId?.let { resources.getString(R.string.timeline_scope_incident) },
        scope.simSlot?.let { resources.getString(R.string.timeline_scope_sim, it + 1) },
        scope.cellKey?.let { resources.getString(R.string.timeline_scope_cell) },
        scope.checkId?.let { resources.getString(R.string.timeline_scope_check) },
    )
    return parts.reduceOrNull { a, b -> resources.getString(R.string.timeline_scope_join, a, b) }.orEmpty()
}

private const val PAGE_ROWS = 40
private const val TWO_TILES = 2
private val WEEK_AXIS_RESERVE = 22.dp
