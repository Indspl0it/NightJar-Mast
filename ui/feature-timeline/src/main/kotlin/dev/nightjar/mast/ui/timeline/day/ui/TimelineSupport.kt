package dev.nightjar.mast.ui.timeline.day.ui

import android.content.Context
import android.content.res.Resources
import dev.nightjar.mast.core.api.model.detection.IncidentCategory
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.evidence.EventGlyph
import dev.nightjar.mast.ui.design.component.kit.NjDelta
import dev.nightjar.mast.ui.design.component.kit.NjDeltaDirection
import dev.nightjar.mast.ui.timeline.R
import dev.nightjar.mast.ui.timeline.day.vm.InfoRow
import dev.nightjar.mast.ui.timeline.day.vm.RowLevel
import dev.nightjar.mast.ui.timeline.day.vm.TileKind
import dev.nightjar.mast.ui.timeline.day.vm.TimelineItem
import dev.nightjar.mast.ui.timeline.day.vm.TimelineRange
import dev.nightjar.mast.ui.timeline.day.vm.TimelineRow
import dev.nightjar.mast.ui.timeline.day.vm.TimelineTile
import dev.nightjar.mast.ui.timeline.day.vm.TimelineWindow
import dev.nightjar.mast.ui.timeline.day.vm.localDayOf
import dev.nightjar.mast.ui.timeline.day.vm.toChart
import nightjar.contract.v1.NetType
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

private const val MINUTE_MS = 60_000L
private const val HOUR_MS = 3_600_000L
private const val TENTH_HOUR_MS = 360_000.0
private const val TEN = 10L
private const val DASH = "–"

/** The chart mark of a row level. Info has no mark. */
fun RowLevel.mark(): ChartMarkLevel? = when (this) {
    RowLevel.BAD -> ChartMarkLevel.Bad
    RowLevel.WARN -> ChartMarkLevel.Warn
    RowLevel.INFO -> null
}

/** The glyph of an event row. */
fun TimelineRow.glyph(): EventGlyph = when (kind) {
    TimelineEventKind.INCIDENT -> when (level) {
        RowLevel.BAD -> EventGlyph.IncidentDot
        RowLevel.WARN -> EventGlyph.IncidentRing
        RowLevel.INFO -> EventGlyph.Plain
    }
    TimelineEventKind.TOWER_CHANGE -> EventGlyph.Cell
    TimelineEventKind.NIGHTJAR_CHANGE -> EventGlyph.Change
    TimelineEventKind.NETWORK_CHANGE, TimelineEventKind.ARRIVAL, TimelineEventKind.GAP,
    TimelineEventKind.MODEM_RESTART, TimelineEventKind.SERVICE_LOST,
    -> EventGlyph.Plain
}

/** A time of day in 24-hour form, in [zone]. */
fun timeLabel(ms: Long, zone: ZoneId, locale: Locale = Locale.getDefault()): String =
    DateTimeFormatter.ofPattern("HH:mm", locale).withZone(zone).format(Instant.ofEpochMilli(ms))

/** A short date such as "30 Nov". */
fun dateLabel(day: LocalDate, locale: Locale = Locale.getDefault()): String =
    day.format(DateTimeFormatter.ofPattern("d MMM", locale))

/** A short label of a row of the week chart, such as "Mon 30". */
fun rowDayLabel(day: LocalDate, locale: Locale = Locale.getDefault()): String =
    day.format(DateTimeFormatter.ofPattern("EEE d", locale))

/**
 * The label between the stepper arrows: "Mon 30 Nov" for a day, "24–30 Nov" for 7 days, "1–30 Nov" for a
 * month. A year shows only when the window ends in another year than [today].
 */
fun windowLabel(window: TimelineWindow, today: LocalDate, locale: Locale = Locale.getDefault()): String {
    val to = window.to
    val from = window.from
    val year = if (to.year != today.year) " ${to.year}" else ""
    val monthDay = DateTimeFormatter.ofPattern("d MMM", locale)
    return when {
        window.range == TimelineRange.DAY -> to.format(DateTimeFormatter.ofPattern("EEE d MMM", locale)) + year
        from.month == to.month && from.year == to.year -> "${from.dayOfMonth}$DASH${to.format(monthDay)}$year"
        else -> "${from.format(monthDay)}$DASH${to.format(monthDay)}$year"
    }
}

/** The plain title of an incident type. */
fun incidentTitleRes(type: IncidentType?): Int = when (type) {
    IncidentType.FORCED_2G -> R.string.timeline_type_forced_2g
    IncidentType.ENCRYPTION_OFF -> R.string.timeline_type_encryption_off
    IncidentType.SIM_ID_REQUESTED -> R.string.timeline_type_sim_id
    IncidentType.UNTRUSTED_TOWER -> R.string.timeline_type_untrusted_cell
    IncidentType.LOCKED_OUT -> R.string.timeline_type_locked_out
    IncidentType.LOCATION_REQUESTED -> R.string.timeline_type_location
    IncidentType.SIM_COMMAND -> R.string.timeline_type_sim_command
    IncidentType.FORWARDING_CHANGED -> R.string.timeline_type_forwarding
    IncidentType.MODEM_CRASHED -> R.string.timeline_type_modem_crashed
    IncidentType.SERVICE_DROPPED -> R.string.timeline_type_service_dropped
    IncidentType.DEVICE_INTEGRITY -> R.string.timeline_type_integrity
    IncidentType.NETWORK_DOWNGRADED -> R.string.timeline_type_network_downgraded
    null -> R.string.timeline_type_alert
}

/** The plain name of a radio, for example "4G". */
fun netLabel(type: NetType?, resources: Resources): String = resources.getString(
    when (type?.toChart()) {
        ChartNetworkType.FiveG -> R.string.timeline_net_5g
        ChartNetworkType.FourG -> R.string.timeline_net_4g
        ChartNetworkType.ThreeG -> R.string.timeline_net_3g
        ChartNetworkType.TwoG -> R.string.timeline_net_2g
        null -> R.string.timeline_net_unknown
    },
)

/** A length of time such as "5 h", "12 min" or "1 h 30 min". Under one minute reads "<1 min". */
fun durationText(ms: Long, resources: Resources): String {
    val minutes = ms.coerceAtLeast(0L) / MINUTE_MS
    val unitMin = resources.getString(R.string.timeline_tile_unit_min)
    val unitHour = resources.getString(R.string.timeline_tile_unit_hour)
    fun part(value: String, unit: String) = resources.getString(R.string.timeline_duration, value, unit)
    if (minutes < 1L) return part(resources.getString(R.string.timeline_tile_under_one_min), unitMin)
    val hours = minutes / 60L
    val rest = minutes % 60L
    return when {
        hours == 0L -> part(minutes.toString(), unitMin)
        rest == 0L -> part(hours.toString(), unitHour)
        else -> "${part(hours.toString(), unitHour)} ${part(rest.toString(), unitMin)}"
    }
}

/** The value and unit of a stat tile. A count has no unit. */
data class TileText(val value: String, val unit: String?)

/** The big text of [tile]. Times under one hour read in minutes, longer times in hours. */
fun tileText(tile: TimelineTile, resources: Resources): TileText {
    if (tile.kind != TileKind.TWO_G) return TileText(tile.value.toString(), null)
    val ms = tile.value.coerceAtLeast(0L)
    val unitMin = resources.getString(R.string.timeline_tile_unit_min)
    val unitHour = resources.getString(R.string.timeline_tile_unit_hour)
    return when {
        ms == 0L -> TileText("0", unitMin)
        ms < MINUTE_MS -> TileText(resources.getString(R.string.timeline_tile_under_one_min), unitMin)
        ms < HOUR_MS -> TileText((ms / MINUTE_MS).toString(), unitMin)
        ms < TEN * HOUR_MS -> {
            val tenths = Math.round(ms / TENTH_HOUR_MS)
            val text = if (tenths % TEN == 0L) (tenths / TEN).toString() else "${tenths / TEN}.${tenths % TEN}"
            TileText(text, unitHour)
        }
        else -> TileText(Math.round(ms / HOUR_MS.toDouble()).toString(), unitHour)
    }
}

/** The label of [tile]. */
fun tileLabel(tile: TimelineTile, resources: Resources): String = when (tile.kind) {
    TileKind.INCIDENTS -> plural(resources, R.plurals.timeline_tile_incidents, tile.value)
    TileKind.TWO_G -> resources.getString(R.string.timeline_tile_two_g)
    TileKind.NEW_CELLS -> plural(resources, R.plurals.timeline_tile_new_cells, tile.value)
    TileKind.NIGHTJAR_CHANGES -> plural(resources, R.plurals.timeline_tile_nightjar_changes, tile.value)
}

/** The value of [tile] as one text, for the "before" note. */
fun tileValueText(value: Long, kind: TileKind, resources: Resources): String =
    if (kind != TileKind.TWO_G) {
        value.toString()
    } else {
        durationText(value, resources)
    }

/** The change of [tile] against the range before, or null when there is none to compare. */
fun tileTrend(tile: TimelineTile, resources: Resources): NjDelta? {
    val previous = tile.previous ?: return null
    val diff = tile.value - previous
    val direction = when {
        diff > 0L -> NjDeltaDirection.Up
        diff < 0L -> NjDeltaDirection.Down
        else -> NjDeltaDirection.Same
    }
    return NjDelta(direction, if (diff == 0L) "" else tileValueText(abs(diff), tile.kind, resources))
}

private fun plural(resources: Resources, id: Int, count: Long): String =
    resources.getQuantityString(id, count.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(), count.toInt())

/** The title of a row. [featureTitle] is the title of the feature of a change that NightJar made. */
fun rowTitle(row: TimelineRow, resources: Resources, featureTitle: String? = null): String = when (row.kind) {
    TimelineEventKind.INCIDENT -> resources.getString(incidentTitleRes(row.incidentType))
    TimelineEventKind.NETWORK_CHANGE ->
        if (row.count > 1) {
            resources.getQuantityString(R.plurals.timeline_row_network_folded, row.count, row.count)
        } else {
            resources.getString(R.string.timeline_row_network, netLabel(row.toNetType, resources))
        }
    TimelineEventKind.TOWER_CHANGE ->
        if (row.count > 1) {
            resources.getQuantityString(R.plurals.timeline_row_cell_folded, row.count, row.count)
        } else {
            resources.getString(
                when (row.state) {
                    TowerState.NEW -> R.string.timeline_row_cell_new
                    TowerState.SUSPECT -> R.string.timeline_row_cell_suspect
                    TowerState.UNTRUSTED -> R.string.timeline_row_cell_untrusted
                    else -> R.string.timeline_row_cell
                },
            )
        }
    TimelineEventKind.ARRIVAL -> resources.getString(
        R.string.timeline_row_arrived,
        row.arrivalPlace ?: resources.getString(R.string.timeline_arrival_country_code, row.arrivalMcc.orEmpty()),
    )
    TimelineEventKind.NIGHTJAR_CHANGE -> featureTitle ?: resources.getString(R.string.timeline_row_change)
    TimelineEventKind.MODEM_RESTART -> resources.getString(R.string.timeline_row_modem_restart)
    TimelineEventKind.SERVICE_LOST ->
        if (row.count > 1) {
            resources.getQuantityString(R.plurals.timeline_row_service_lost_folded, row.count, row.count)
        } else {
            resources.getString(R.string.timeline_row_service_lost)
        }
    // A monitoring gap is never a row of the list.
    TimelineEventKind.GAP -> ""
}

/**
 * The sub-line of a row: the facts of the event, then the time. In the day view the time is at the
 * end of the row, so the sub-line adds it only for a fold ("until 11:40"). The 7-day and 30-day views
 * show the date at the end, so the sub-line adds the time.
 */
fun rowSub(
    row: TimelineRow,
    range: TimelineRange,
    zone: ZoneId,
    resources: Resources,
    locale: Locale = Locale.getDefault(),
): String? {
    val parts = ArrayList<String>()
    val sim = simText(row, resources)
    when (row.kind) {
        TimelineEventKind.INCIDENT -> {
            parts += resources.getString(
                when (row.level) {
                    RowLevel.BAD -> R.string.timeline_level_bad
                    RowLevel.WARN -> R.string.timeline_level_warn
                    RowLevel.INFO -> R.string.timeline_level_info
                },
            )
            parts += sim
            if (row.protectedByAction) parts += resources.getString(R.string.timeline_sub_blocked)
            if (row.count > 1) parts += resources.getString(R.string.timeline_sub_times, row.count)
        }
        TimelineEventKind.NETWORK_CHANGE -> {
            val from = row.fromNetType
            if (row.count == 1 && from != null) {
                parts += resources.getString(R.string.timeline_sub_from_net, netLabel(from, resources))
            }
            parts += sim
        }
        TimelineEventKind.TOWER_CHANGE -> {
            row.towerName?.let { parts += it }
            row.towerNet?.let { parts += netLabel(it, resources) }
            parts += sim
        }
        TimelineEventKind.ARRIVAL -> parts += sim
        TimelineEventKind.NIGHTJAR_CHANGE -> {
            parts += sim
            row.change?.let { change ->
                parts += outcomeText(change, resources)
                parts += sourceText(change, resources)
            }
        }
        TimelineEventKind.MODEM_RESTART, TimelineEventKind.SERVICE_LOST -> parts += sim
        TimelineEventKind.GAP -> Unit
    }
    when {
        row.count > 1 -> parts += resources.getString(R.string.timeline_sub_until, timeLabel(row.endMs, zone, locale))
        range == TimelineRange.MONTH -> parts += timeLabel(row.endMs, zone, locale)
    }
    if (parts.isEmpty()) return null
    return parts.reduce { a, b -> resources.getString(R.string.timeline_sub_join, a, b) }
}

/**
 * The end text of a row: the time in the day and 7-day views (the 7-day list puts its rows under a day
 * header), the date in the month view.
 */
fun rowEnd(row: TimelineRow, range: TimelineRange, zone: ZoneId, locale: Locale = Locale.getDefault()): String {
    val at = rowAt(row)
    return if (range == TimelineRange.MONTH) dateLabel(localDayOf(at, zone), locale) else timeLabel(at, zone, locale)
}

/** The time that places [row] in the list: the latest event of the row. */
fun rowAt(row: TimelineRow): Long = row.endMs

/** The header of a day group in the 7-day list: "Mon 30 Nov". */
fun dayHeader(day: LocalDate, locale: Locale = Locale.getDefault()): String =
    day.format(DateTimeFormatter.ofPattern("EEE d MMM", locale))

/**
 * The entries of the 7-day list in groups by local day, newest day first, in list order. An event
 * row goes under the day of [rowAt]. An Info row goes under the day of its fold, after the event rows
 * of that day.
 */
fun groupByDay(items: List<TimelineItem>): List<Pair<LocalDate, List<TimelineItem>>> {
    val groups = ArrayList<Pair<LocalDate, MutableList<TimelineItem>>>()
    for (item in items) {
        val last = groups.lastOrNull()
        if (last != null && last.first == item.day) last.second += item else groups += item.day to mutableListOf(item)
    }
    return groups
}

/** The title of a folded Info row: the incident type. It is never the word "Info". */
fun infoTitle(row: InfoRow, resources: Resources): String = resources.getString(incidentTitleRes(row.type))

/**
 * The sub-line of a folded Info row: the layer, the SIMs, the number of findings (only above one) and
 * the time span of the findings. The month list shows the date at the end, so the span is always in the
 * sub-line. In the day and 7-day lists the time at the end is the last finding.
 */
fun infoSub(row: InfoRow, zone: ZoneId, resources: Resources, locale: Locale = Locale.getDefault()): String {
    val parts = ArrayList<String>()
    parts += resources.getString(R.string.timeline_level_info)
    parts += infoSims(row, resources)
    if (row.count > 1) parts += resources.getString(R.string.timeline_sub_times, row.count)
    val first = timeLabel(row.firstMs, zone, locale)
    val last = timeLabel(row.lastMs, zone, locale)
    parts += if (first == last) first else resources.getString(R.string.timeline_sub_span, first, last)
    return parts.reduce { a, b -> resources.getString(R.string.timeline_sub_join, a, b) }
}

/** The end text of a folded Info row: the time of its last finding, the date in the month view. */
fun infoEnd(row: InfoRow, range: TimelineRange, zone: ZoneId, locale: Locale = Locale.getDefault()): String =
    if (range == TimelineRange.MONTH) dateLabel(row.day, locale) else timeLabel(row.lastMs, zone, locale)

private fun infoSims(row: InfoRow, resources: Resources): String {
    if (row.deviceWide) return resources.getString(R.string.timeline_sub_whole_phone)
    return row.simIndexes
        .map { resources.getString(R.string.timeline_sub_sim, it + 1) }
        .reduce { a, b -> resources.getString(R.string.timeline_scope_join, a, b) }
}

/** The plain name of a category, for its chip and its empty text. */
fun categoryLabelRes(category: IncidentCategory): Int = when (category) {
    IncidentCategory.ENCRYPTION -> R.string.timeline_category_encryption
    IncidentCategory.IDENTITY -> R.string.timeline_category_identity
    IncidentCategory.TOWERS -> R.string.timeline_category_towers
    IncidentCategory.NETWORK -> R.string.timeline_category_network
    IncidentCategory.LOCATION -> R.string.timeline_category_location
    IncidentCategory.SIM_AND_CALLS -> R.string.timeline_category_sim_and_calls
    IncidentCategory.PHONE -> R.string.timeline_category_phone
}

private fun simText(row: TimelineRow, resources: Resources): String = when {
    row.simIndex >= 0 -> resources.getString(R.string.timeline_sub_sim, row.simIndex + 1)
    row.kind == TimelineEventKind.NIGHTJAR_CHANGE -> resources.getString(R.string.timeline_sub_all_sims)
    else -> resources.getString(R.string.timeline_sub_whole_phone)
}

private fun outcomeText(change: ChangeEntry, resources: Resources): String = resources.getString(
    when (change.outcome) {
        ChangeOutcome.READ_BACK -> R.string.timeline_outcome_applied
        ChangeOutcome.HELD -> R.string.timeline_outcome_held
        ChangeOutcome.FAILED -> R.string.timeline_outcome_failed
    },
)

private fun sourceText(change: ChangeEntry, resources: Resources): String = resources.getString(
    when (change.source) {
        ChangeSource.YOU -> R.string.timeline_source_you
        ChangeSource.LEVEL -> R.string.timeline_source_level
        ChangeSource.RULE -> R.string.timeline_source_rule
        ChangeSource.ATTACK -> R.string.timeline_source_attack
    },
)

/**
 * The title of the feature behind a change, or null. [keys] maps a feature ID to the name of its
 * title string. A level change has no feature, so it gives null.
 */
fun featureTitle(context: Context, keys: Map<String, String>, featureId: String?): String? {
    val key = featureId?.let { keys[it] } ?: return null
    @Suppress("DiscouragedApi")
    val id = context.resources.getIdentifier(key, "string", context.packageName)
    return if (id != 0) context.resources.getString(id) else null
}
