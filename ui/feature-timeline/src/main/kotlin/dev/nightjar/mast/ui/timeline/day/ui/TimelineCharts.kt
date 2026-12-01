package dev.nightjar.mast.ui.timeline.day.ui

import dev.nightjar.mast.ui.design.chart.core.incidentMarkSwatch
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.LegendItem
import dev.nightjar.mast.ui.design.chart.core.LegendSwatch
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.time.CalendarDay
import dev.nightjar.mast.ui.design.chart.time.DayLadderData
import dev.nightjar.mast.ui.design.chart.time.DayRow
import dev.nightjar.mast.ui.design.chart.time.DayRowMark
import dev.nightjar.mast.ui.design.chart.time.DayRowsData
import dev.nightjar.mast.ui.design.chart.time.LadderMark
import dev.nightjar.mast.ui.design.chart.time.LadderSim
import dev.nightjar.mast.ui.design.chart.time.MonthCalendarData
import dev.nightjar.mast.ui.design.chart.time.NetworkShare
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.timeline.R
import dev.nightjar.mast.ui.timeline.day.vm.DayDigest
import dev.nightjar.mast.ui.timeline.day.vm.NetSpan
import dev.nightjar.mast.ui.timeline.day.vm.RowLevel
import dev.nightjar.mast.ui.timeline.day.vm.SimInfo
import dev.nightjar.mast.ui.timeline.day.vm.SimShare
import dev.nightjar.mast.ui.timeline.day.vm.TimelineContent
import dev.nightjar.mast.ui.timeline.day.vm.TimelineRange
import dev.nightjar.mast.ui.timeline.day.vm.TimelineWindow
import dev.nightjar.mast.ui.timeline.day.vm.toChart
import java.time.YearMonth
import java.util.Locale

/** The chart spans of network spans. A network type with no ramp colour is an unknown span. */
internal fun chartSpans(spans: List<NetSpan>): List<ChartSpan<ChartNetworkType>> =
    spans.filter { it.endMs >= it.startMs }.map { span ->
        val state: SpanState<ChartNetworkType> = span.netType.toChart()?.let { SpanState.Known(it) } ?: SpanState.Unknown
        ChartSpan(span.startMs, span.endMs, state)
    }

/** The time on each network type of one SIM, in the form of the colour key. */
internal fun networkShareOf(share: SimShare): NetworkShare {
    val millis = HashMap<ChartNetworkType, Long>()
    for ((type, ms) in share.timeMs) {
        val chart = type.toChart() ?: continue
        millis[chart] = (millis[chart] ?: 0L) + ms
    }
    return NetworkShare(millis, share.unknownMs)
}

/** "SIM 1 · Carrier A", or "SIM 1" when the carrier is not known. */
internal fun simLabel(sim: SimInfo, resources: Resources): String {
    val number = sim.index + 1
    val carrier = sim.carrierName
    return if (carrier.isNullOrBlank()) {
        resources.getString(R.string.timeline_share_sim, number)
    } else {
        resources.getString(R.string.timeline_share_sim_carrier, number, carrier)
    }
}

/** The ladder of one day. A mark of the whole phone goes on the first SIM. */
internal fun dayLadderData(ready: TimelineContent.Ready, window: TimelineWindow, resources: Resources): DayLadderData {
    val digest = ready.days.firstOrNull() ?: DayDigest(window.to, emptyMap(), emptyMap(), emptyList(), emptyList())
    return DayLadderData(
        date = window.to,
        zone = ready.zone,
        nowMillis = ready.nowMs,
        sims = ready.sims.mapIndexed { position, sim ->
            LadderSim(
                title = simLabel(sim, resources),
                spans = chartSpans(digest.spans[sim.index].orEmpty()),
                marks = digest.marks
                    .filter { it.simIndex == sim.index || (it.simIndex < 0 && position == 0) }
                    .mapNotNull { mark ->
                        val level = mark.level.mark() ?: return@mapNotNull null
                        // Only a threat carries a label, so the chart stays quiet.
                        val label = if (level == ChartMarkLevel.Bad) resources.getString(incidentTitleRes(mark.type)) else null
                        LadderMark(mark.atMs, level, label)
                    },
                cellChanges = digest.cellChangesMs[sim.index].orEmpty(),
                nightJarChanges = digest.changesMs,
                notEncrypted = digest.notEncrypted[sim.index].orEmpty(),
            )
        },
    )
}

/** One row for each day, newest first, as the 7-day chart takes it. */
internal fun weekRowsData(ready: TimelineContent.Ready, locale: Locale): DayRowsData = DayRowsData(
    zone = ready.zone,
    rows = ready.days.asReversed().map { digest -> weekRow(digest, ready, locale) },
)

private fun weekRow(digest: DayDigest, ready: TimelineContent.Ready, locale: Locale) = DayRow(
    date = digest.day,
    label = rowDayLabel(digest.day, locale),
    lanes = ready.sims.map { chartSpans(digest.spans[it.index].orEmpty()) },
    marks = digest.marks.mapNotNull { mark -> mark.level.mark()?.let { DayRowMark(mark.atMs, it) } },
    changes = digest.changesMs,
    selected = false,
    observedUntilMillis = if (digest.day == ready.today) ready.nowMs else null,
    notEncrypted = ready.sims.map { digest.notEncrypted[it.index].orEmpty() },
    notInstalled = digest.notInstalled,
)

/** The month as a calendar. A day after today has no data and shows its number only. */
internal fun monthData(ready: TimelineContent.Ready, window: TimelineWindow): MonthCalendarData {
    val month = YearMonth.from(window.from)
    return MonthCalendarData(
        month = month,
        zone = ready.zone,
        days = ready.days.filter { !it.day.isAfter(ready.today) }.map { digest ->
            CalendarDay(
                date = digest.day,
                sims = ready.sims.map { chartSpans(digest.spans[it.index].orEmpty()) },
                incident = digest.worst?.mark(),
                notEncrypted = ready.sims.map { digest.notEncrypted[it.index].orEmpty() },
            )
        },
        selected = null,
        today = if (YearMonth.from(ready.today) == month) ready.today else null,
    )
}

/**
 * The key of the chart: only the marks that the range has, a NightJar change tick where the chart
 * draws one, the cell change dot and the not-encrypted dashes of the day ladder, and "Not monitored"
 * when the chart has hatched time.
 */
@Composable
internal fun rememberKeyItems(ready: TimelineContent.Ready, range: TimelineRange): List<LegendItem> {
    val colors = NjMastTheme.colors
    val likely = stringResource(R.string.timeline_key_likely_attack)
    val worth = stringResource(R.string.timeline_key_worth_a_look)
    val change = stringResource(R.string.timeline_key_change)
    val cell = stringResource(R.string.timeline_key_cell_change)
    val plain = stringResource(R.string.timeline_key_not_encrypted)
    val hatched = stringResource(R.string.timeline_key_not_watching)
    val badSwatch = incidentMarkSwatch(ChartMarkLevel.Bad)
    val warnSwatch = incidentMarkSwatch(ChartMarkLevel.Warn)
    return remember(ready, range, colors, likely, worth, change, cell, plain, hatched, badSwatch, warnSwatch) {
        val levels = ready.days.flatMap { day -> day.marks.map { it.level } }.toSet()
        val shown = ready.sims.map { it.index }.toSet()
        buildList {
            if (RowLevel.BAD in levels) add(LegendItem(likely, badSwatch))
            if (RowLevel.WARN in levels) add(LegendItem(worth, warnSwatch))
            if (range != TimelineRange.MONTH && ready.days.any { it.changesMs.isNotEmpty() }) {
                add(LegendItem(change, LegendSwatch.Tick(colors.primary)))
            }
            if (range == TimelineRange.DAY &&
                ready.days.any { day -> shown.any { day.cellChangesMs[it].orEmpty().isNotEmpty() } }
            ) {
                add(LegendItem(cell, LegendSwatch.Dot(colors.text1)))
            }
            // Every range draws time without encryption dashed: the ladder line, the day bars, the calendar strips.
            if (ready.days.any { day -> shown.any { day.notEncrypted[it].orEmpty().isNotEmpty() } }) {
                add(LegendItem(plain, LegendSwatch.Dashes(colors.text2)))
            }
            if (ready.shares.any { it.unknownMs > 0L } || ready.notWatchingMs > 0L) {
                add(LegendItem(hatched, LegendSwatch.Hatched))
            }
        }
    }
}

/**
 * The index of the day row at height [y] of the 7-day chart, or null when [y] is in the axis or
 * outside the chart. The rows share the height above the axis, which takes [axisReserve].
 */
internal fun weekRowAt(y: Float, height: Float, rows: Int, axisReserve: Float): Int? {
    if (rows <= 0 || y < 0f || height <= axisReserve) return null
    val area = height - axisReserve
    if (y >= area) return null
    return (y / area * rows).toInt().coerceIn(0, rows - 1)
}
