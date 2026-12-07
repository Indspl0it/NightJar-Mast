package dev.nightjar.mast.ui.status.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.RouteRanges
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.ui.design.chart.core.ChartLegend
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.core.networkRampLegend
import dev.nightjar.mast.ui.design.chart.time.DayRow
import dev.nightjar.mast.ui.design.chart.time.DayRowMark
import dev.nightjar.mast.ui.design.chart.time.DayRows
import dev.nightjar.mast.ui.design.chart.time.DayRowsData
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjTile
import dev.nightjar.mast.ui.design.component.kit.NjTileGrid
import dev.nightjar.mast.ui.design.component.kit.NjTileState
import dev.nightjar.mast.ui.design.component.verdict.SimRow
import dev.nightjar.mast.ui.design.component.verdict.encryptionOf
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.status.R
import dev.nightjar.mast.ui.status.vm.CheckLine
import dev.nightjar.mast.ui.status.vm.CheckLineState
import dev.nightjar.mast.ui.status.vm.StatusBody
import dev.nightjar.mast.ui.status.vm.WeekDayLine
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** The SIM rows. No SIM, no group. A row opens the SIM detail. */
@Composable
fun StatusSims(body: StatusBody, navigator: FeatureNavigator, modifier: Modifier = Modifier) {
    if (body.sims.isEmpty()) return
    val summary = stringResource(R.string.status_sim_signal_summary)
    val lastValues = stringResource(R.string.status_sim_last_values)
    NjGroupedList(items = body.sims, modifier = modifier) { sim ->
        SimRow(
            sim = sim.number,
            operator = sim.carrier,
            netType = sim.netType,
            dbm = sim.dbm,
            bars = sim.bars,
            encryption = encryptionOf(sim.encrypted, body.modemLogsEncrypted),
            meta = simMeta(sim.cell, sim.state),
            stale = sim.stale,
            staleLabel = lastValues.takeIf { sim.stale && sim.dbm != null },
            chartSummary = summary.takeIf { sim.bars.any { it.dbm != null } },
            onClick = { navigator.navigate(Route.Sim(sim.sim.index)) },
        )
    }
}

/** The Guard row, or the Lockdown row while a lockdown is on. It opens Protect. */
@Composable
fun StatusGuard(body: StatusBody, navigator: FeatureNavigator, modifier: Modifier = Modifier) {
    val guard = body.guard ?: return
    val dim = if (body.monitoring == MonitoringState.STARTING) DIMMED_ALPHA else 1f
    NjCard(modifier = modifier.alpha(dim), flush = true) {
        NjRow(
            title = stringResource(
                if (guard.lockdown) R.string.status_guard_lockdown_title else R.string.status_guard_title,
            ),
            sub = guardSub(guard),
            lead = { NjRowLead(icon = if (guard.lockdown) "lock" else "shield") },
            showChevron = true,
            onClick = { navigator.navigate(Route.Protect) },
        )
    }
}

/**
 * The 9 check tiles. A tile opens the page of its check.
 *
 * A clear tile has no second line. The Encryption tile reads "Off" only when a SIM reports a link
 * without ciphering. A state that the modem does not report stays "NA".
 */
@Composable
fun StatusChecks(body: StatusBody, navigator: FeatureNavigator, modifier: Modifier = Modifier) {
    val starting = body.monitoring == MonitoringState.STARTING
    val notVisible = stringResource(R.string.status_check_not_visible)
    val off = stringResource(R.string.status_check_off)
    val encryptionOff = stringResource(R.string.status_check_encryption_off)
    val plainLink = body.sims.any { it.encrypted == false }
    val tiles = body.checks.map { line ->
        NjTile(
            name = stringResource(checkTitle(line.kind)),
            icon = tileIcon(line, starting),
            state = tileState(line, starting),
            sub = when {
                starting -> null
                line.kind == CheckKind.ENCRYPTION && line.state == CheckLineState.UNKNOWN && plainLink -> encryptionOff
                line.state == CheckLineState.UNKNOWN -> notVisible
                line.state == CheckLineState.OFF -> off
                else -> null
            },
            onClick = { navigator.navigate(Route.Check(line.kind)) },
        )
    }
    val live = body.checks.count { it.state == CheckLineState.CLEAR || it.state == CheckLineState.FLAGGED }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.status_checks_title),
            aside = if (starting) {
                stringResource(R.string.status_checks_starting)
            } else {
                stringResource(R.string.status_checks_live, live, body.checks.size)
            },
        )
        NjTileGrid(tiles = tiles, columns = TILE_COLUMNS)
    }
}

internal fun tileState(line: CheckLine, starting: Boolean): NjTileState = when {
    starting -> NjTileState.Dimmed
    line.state == CheckLineState.FLAGGED -> NjTileState.Flagged
    line.state == CheckLineState.CLEAR -> NjTileState.Clear
    else -> NjTileState.Dimmed
}

internal fun tileIcon(line: CheckLine, starting: Boolean): String = when {
    starting -> ICON_DIMMED
    line.state == CheckLineState.FLAGGED -> ICON_FLAGGED
    line.state == CheckLineState.CLEAR -> ICON_CLEAR
    else -> ICON_DIMMED
}

/** The last 7 days: one row of network spans for each day, today first, and the facts under it. */
@Composable
fun StatusWeek(body: StatusBody, navigator: FeatureNavigator, zone: ZoneId, modifier: Modifier = Modifier) {
    val week = body.week
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.status_week_title),
            linkLabel = stringResource(R.string.status_week_timeline),
            onLink = { navigator.navigate(Route.Timeline()) },
        )
        if (week.rows.isNotEmpty()) {
            val labels = remember(zone) { DateTimeFormatter.ofPattern("EEE", Locale.getDefault()) }
            val data = DayRowsData(
                zone = zone,
                rows = week.rows.mapIndexed { index, row -> dayRow(row, labels, index == 0) },
            )
            Box(modifier = Modifier.fillMaxWidth()) {
                DayRows(data = data, modifier = Modifier.fillMaxWidth())
                DayTapTargets(week.rows, navigator, Modifier.matchParentSize())
            }
            val netLabels = listOf(ChartNetworkType.FiveG, ChartNetworkType.FourG, ChartNetworkType.TwoG)
                .associateWith { netName(it) }
            ChartLegend(items = networkRampLegend(netLabels.keys.toList()) { netLabels.getValue(it) })
            Text(
                text = weekFactsText(week.facts),
                style = NjMastTheme.type.rowSub,
                color = NjMastTheme.colors.text2,
            )
        }
    }
}

@Composable
private fun DayTapTargets(rows: List<WeekDayLine>, navigator: FeatureNavigator, modifier: Modifier) {
    val format = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM) }
    Column(modifier = modifier) {
        rows.forEach { row ->
            val description = stringResource(R.string.status_week_open_day, format.format(row.date))
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clickable { navigator.navigate(Route.Timeline(day = row.date.toString(), range = RouteRanges.DAY)) }
                    .semantics { contentDescription = description },
            )
        }
    }
}

private fun dayRow(row: WeekDayLine, labels: DateTimeFormatter, selected: Boolean): DayRow = DayRow(
    date = row.date,
    label = labels.format(row.date),
    lanes = row.lanes.map { lane ->
        lane.mapNotNull { span ->
            span.netType?.let {
                ChartSpan(startMillis = span.startMs, endMillis = span.endMs, state = SpanState.Known(it))
            }
        }
    }.ifEmpty { listOf(emptyList()) },
    marks = row.marks.map { mark ->
        DayRowMark(
            atMillis = mark.atMs,
            level = if (mark.verdict == Verdict.LIKELY_ATTACK) ChartMarkLevel.Bad else ChartMarkLevel.Warn,
        )
    },
    changes = row.changes,
    selected = selected,
    observedUntilMillis = row.observedUntilMs,
)

private const val TILE_COLUMNS = 3
private const val DIMMED_ALPHA = 0.6f
private const val ICON_CLEAR = "check_circle"
private const val ICON_FLAGGED = "error"
private const val ICON_DIMMED = "radio_button_unchecked"
