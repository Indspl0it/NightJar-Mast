package dev.nightjar.mast.ui.health.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.RouteRanges
import dev.nightjar.mast.ui.design.chart.time.RestartMark
import dev.nightjar.mast.ui.design.chart.time.RestartWeek
import dev.nightjar.mast.ui.design.chart.time.RestartWeekData
import dev.nightjar.mast.ui.design.component.kit.NjBadgeTone
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjHeaderCard
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.health.R
import dev.nightjar.mast.ui.health.ui.MonitoringActions
import dev.nightjar.mast.ui.health.ui.durationText
import dev.nightjar.mast.ui.health.ui.weekdayText
import dev.nightjar.mast.ui.health.ui.weekdayTime
import dev.nightjar.mast.ui.health.vm.HealthUiState
import dev.nightjar.mast.ui.health.vm.RestartUi
import dev.nightjar.mast.ui.health.vm.COVERAGE_DAYS
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** The most restart cards the restarts page shows. */
const val MAX_CRASH_ROWS: Int = 50

/** What the restarts page shows. */
sealed interface CrashListContent {
    /** The health feed gave no restart list. */
    data object NotKnown : CrashListContent

    /** No modem restart in the last 7 days. */
    data object Empty : CrashListContent

    /**
     * Restarts, newest first, at most [MAX_CRASH_ROWS].
     *
     * @property hidden The number of older restarts not shown.
     */
    data class Items(val restarts: List<RestartUi>, val hidden: Int) : CrashListContent
}

/** The restarts page content from the restarts of this week (null when unknown). */
fun crashListContent(restarts: List<RestartUi>?): CrashListContent = when {
    restarts == null -> CrashListContent.NotKnown
    restarts.isEmpty() -> CrashListContent.Empty
    else -> {
        val newest = restarts.sortedByDescending { it.atMs }
        val hidden = (newest.size - MAX_CRASH_ROWS).coerceAtLeast(0)
        CrashListContent.Items(newest.take(MAX_CRASH_ROWS), hidden)
    }
}

/**
 * The restart marks of [restarts] on the [COVERAGE_DAYS] days that end on the day of [nowMs]. A restart
 * outside these days has no mark. A mark sits at the time of its restart within the day.
 */
internal fun restartMarks(restarts: List<RestartUi>, nowMs: Long, zone: ZoneId): List<RestartMark> {
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val first = today.minusDays(COVERAGE_DAYS - 1)
    return restarts.mapNotNull { restart ->
        val at = Instant.ofEpochMilli(restart.atMs).atZone(zone)
        val index = ChronoUnit.DAYS.between(first, at.toLocalDate()).toInt()
        if (index !in 0 until COVERAGE_DAYS.toInt()) return@mapNotNull null
        val fraction = at.toLocalTime().toSecondOfDay().toFloat() / SECONDS_PER_DAY
        RestartMark(dayIndex = index, dayFraction = fraction, filled = true)
    }
}

/**
 * The restarts page of the Monitoring screen: the header, the week strip, one card per modem restart
 * and the limit line. Each card shows when the modem was gone for how long, and where, when the place is known.
 */
@Composable
fun RestartsScreen(state: HealthUiState, actions: MonitoringActions) {
    val spacing = NjMastTheme.spacing
    val content = remember(state.restartsThisWeek) { crashListContent(state.restartsThisWeek) }
    Column(modifier = Modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        NjTopBar(title = stringResource(R.string.restarts_title), onBack = actions.onClosePage)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide),
            verticalArrangement = Arrangement.spacedBy(spacing.l),
        ) {
            RestartsHeader(content)
            if (content is CrashListContent.Items || content is CrashListContent.Empty) {
                val restarts = (content as? CrashListContent.Items)?.restarts.orEmpty()
                WeekStrip(restarts, state)
            }
            when (content) {
                CrashListContent.NotKnown -> NjEmptyLine(stringResource(R.string.restarts_not_known), icon = "help")
                CrashListContent.Empty -> NjEmptyLine(stringResource(R.string.restarts_empty), icon = "restart_alt")
                is CrashListContent.Items -> RestartCards(content, state, actions)
            }
        }
    }
}

@Composable
private fun RestartsHeader(content: CrashListContent) {
    when (content) {
        CrashListContent.NotKnown -> NjHeaderCard(
            title = stringResource(R.string.restarts_hero_not_known),
            icon = "help",
            tone = NjBadgeTone.Neutral,
            subLines = listOf(stringResource(R.string.restarts_hero_no_list)),
        )
        CrashListContent.Empty -> NjHeaderCard(
            title = stringResource(R.string.restarts_hero_none),
            icon = "restart_alt",
            tone = NjBadgeTone.Ok,
            subLines = listOf(stringResource(R.string.restarts_hero_range)),
        )
        is CrashListContent.Items -> {
            val total = content.restarts.size + content.hidden
            NjHeaderCard(
                title = pluralStringResource(R.plurals.restarts_hero_count, total, total),
                icon = "restart_alt",
                tone = NjBadgeTone.Ok,
                subLines = listOf(
                    stringResource(R.string.restarts_hero_range),
                    stringResource(R.string.restarts_hero_back),
                ),
            )
        }
    }
}

@Composable
private fun WeekStrip(restarts: List<RestartUi>, state: HealthUiState) {
    val data = remember(restarts, state.nowMs, state.zone) {
        val today = Instant.ofEpochMilli(state.nowMs).atZone(state.zone).toLocalDate()
        val labels = (COVERAGE_DAYS - 1 downTo 0).map { back ->
            weekdayText(today.minusDays(back).atStartOfDay(state.zone).toInstant().toEpochMilli(), state.zone)
        }
        RestartWeekData(labels, restartMarks(restarts, state.nowMs, state.zone))
    }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        RestartWeek(data)
        Row(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            NjSymbol(name = "circle", contentDescription = null, color = NjMastTheme.colors.text1, size = LEGEND_DOT)
            Text(
                text = stringResource(R.string.restarts_legend_modem),
                style = NjMastTheme.type.rowSub,
                color = NjMastTheme.colors.text2,
            )
        }
    }
}

@Composable
private fun RestartCards(content: CrashListContent.Items, state: HealthUiState, actions: MonitoringActions) {
    val spacing = NjMastTheme.spacing
    Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.restarts_group))
        content.restarts.forEach { restart -> RestartCard(restart, state, actions) }
        if (content.hidden > 0) {
            Text(
                text = pluralStringResource(R.plurals.restarts_hidden, content.hidden, content.hidden),
                style = NjMastTheme.type.rowSub,
                color = NjMastTheme.colors.text3,
            )
        }
    }
}

@Composable
private fun RestartCard(restart: RestartUi, state: HealthUiState, actions: MonitoringActions) {
    val colors = NjMastTheme.colors
    val spacing = NjMastTheme.spacing
    val context = LocalContext.current
    NjCard {
        Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
            Row(horizontalArrangement = Arrangement.spacedBy(spacing.m), verticalAlignment = Alignment.CenterVertically) {
                NjSymbol(name = "memory", contentDescription = null, color = colors.text2)
                Text(
                    text = stringResource(R.string.restart_card_title),
                    style = NjMastTheme.type.rowTitle,
                    color = colors.text1,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = weekdayTime(restart.atMs, state.zone),
                    style = NjMastTheme.type.rowSub,
                    color = colors.text2,
                )
            }
            // The cause comes from the restart record. A record without one shows no cause row.
            restart.cause?.let { cause -> KeyValue(stringResource(R.string.restart_key_cause), cause) }
            // A restart that the store holds as a point in time has no length, so there is no Back row.
            if (restart.durationMs > 0L) {
                KeyValue(
                    key = stringResource(R.string.restart_key_back),
                    value = stringResource(R.string.restart_back_after, durationText(context, restart.durationMs)),
                )
            }
            restart.placeName?.let { place -> KeyValue(stringResource(R.string.restart_key_place), place) }
            NjButton(
                text = stringResource(R.string.restart_show_timeline),
                onClick = {
                    val day = Instant.ofEpochMilli(restart.atMs).atZone(state.zone).toLocalDate()
                    actions.onNavigate(Route.Timeline(day = day.toString(), range = RouteRanges.DAY))
                },
                style = NjButtonStyle.Text,
                icon = "view_timeline",
                compact = true,
            )
        }
    }
}

@Composable
private fun KeyValue(key: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
        Text(text = key, style = NjMastTheme.type.rowSub, color = NjMastTheme.colors.text3)
        Text(
            text = value,
            style = NjMastTheme.type.rowSub,
            color = NjMastTheme.colors.text1,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

private const val SECONDS_PER_DAY = 86_400f
private val LEGEND_DOT = 12.dp
