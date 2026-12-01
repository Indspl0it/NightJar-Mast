package dev.nightjar.mast.ui.timeline.day.vm

import androidx.compose.runtime.Immutable
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.RouteRanges
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.core.api.read.TowerTrust
import nightjar.contract.v1.NetType
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** The range of the timeline: one day, the 7 days that end on a day, or one calendar month. */
enum class TimelineRange(val routeKey: String) {
    DAY(RouteRanges.DAY),
    WEEK(RouteRanges.WEEK),
    MONTH(RouteRanges.MONTH),
    ;

    companion object {
        /** The range of a route value. An unknown value gives the 7 days. */
        fun fromRoute(key: String): TimelineRange = entries.firstOrNull { it.routeKey == key } ?: WEEK
    }
}

/** The event filter of the timeline. */
enum class TimelineFilter(val routeKey: String) {
    ALL(Route.Timeline.FILTER_ALL),
    INCIDENTS(Route.Timeline.FILTER_INCIDENTS),
    NETWORK(Route.Timeline.FILTER_NETWORK),
    CELLS(Route.Timeline.FILTER_CELLS),
    CHANGES(Route.Timeline.FILTER_CHANGES),
    GAPS(Route.Timeline.FILTER_GAPS),
    ;

    companion object {
        /** The filter of a route value. An unknown value gives all events. */
        fun fromRoute(key: String): TimelineFilter = entries.firstOrNull { it.routeKey == key } ?: ALL
    }
}

/**
 * What the list is narrowed to. A "Show in Timeline" link of an incident, a cell, a SIM or a check
 * sets one of these. [NONE] shows everything.
 */
@Immutable
data class TimelineScope(
    val incidentId: Long? = null,
    val simSlot: Int? = null,
    val cellKey: String? = null,
    val checkId: String? = null,
) {
    /** True when the list shows less than the whole range. */
    val isNarrowed: Boolean
        get() = incidentId != null || simSlot != null || cellKey != null || checkId != null

    companion object {
        /** No narrowing. */
        val NONE = TimelineScope()

        /** The scope of a timeline route. */
        fun of(route: Route.Timeline): TimelineScope =
            TimelineScope(route.incidentId, route.simSlot, route.cellKey, route.checkId)
    }
}

/** What the user chose: the range, the day it ends on, the filter and the scope. */
@Immutable
data class TimelineControls(
    val range: TimelineRange,
    val anchor: LocalDate,
    val filter: TimelineFilter = TimelineFilter.ALL,
    val scope: TimelineScope = TimelineScope.NONE,
)

/**
 * The days that the screen shows.
 *
 * @property from the first day.
 * @property to the last day. For a month this can be after today.
 * @property canStepNext false when the window already reaches today.
 */
@Immutable
data class TimelineWindow(
    val range: TimelineRange,
    val from: LocalDate,
    val to: LocalDate,
    val canStepNext: Boolean,
) {
    /** The first day to read and the last: days after today have no data. */
    fun readDays(today: LocalDate): List<LocalDate> {
        val last = if (to.isAfter(today)) today else to
        return generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(last) }.toList()
    }

    /** The number of days of the window, future days included. */
    val dayCount: Int
        get() = (to.toEpochDay() - from.toEpochDay() + 1).toInt()
}

/** The window of [range] that holds [anchor]. A day after [today] gives the window of [today]. */
fun windowOf(range: TimelineRange, anchor: LocalDate, today: LocalDate): TimelineWindow {
    val end = if (anchor.isAfter(today)) today else anchor
    return when (range) {
        TimelineRange.DAY -> TimelineWindow(range, end, end, canStepNext = end.isBefore(today))
        TimelineRange.WEEK -> TimelineWindow(range, end.minusDays(WEEK_DAYS - 1), end, canStepNext = end.isBefore(today))
        TimelineRange.MONTH -> {
            val month = YearMonth.from(end)
            TimelineWindow(range, month.atDay(1), month.atEndOfMonth(), canStepNext = month.isBefore(YearMonth.from(today)))
        }
    }
}

/** The anchor one step away: [direction] is 1 for later and -1 for earlier. It never passes [today]. */
fun stepAnchor(range: TimelineRange, anchor: LocalDate, today: LocalDate, direction: Int): LocalDate {
    val moved = when (range) {
        TimelineRange.DAY -> anchor.plusDays(direction.toLong())
        TimelineRange.WEEK -> anchor.plusDays(WEEK_DAYS * direction)
        TimelineRange.MONTH -> anchor.plusMonths(direction.toLong())
    }
    return if (moved.isAfter(today)) today else moved
}

internal const val WEEK_DAYS = 7L

/**
 * The time range of [window] for an export: from the start of its first day to now, or to the end of
 * its last day when that is earlier. A window that starts after [nowMs] (a clock that moved back)
 * gives its whole days.
 */
fun exportRangeOf(window: TimelineWindow, zone: ZoneId, nowMs: Long): Route.ExportRange {
    val fromMs = window.from.atStartOfDay(zone).toInstant().toEpochMilli().coerceAtLeast(0L)
    val endMs = window.to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli().coerceAtLeast(fromMs + 1)
    val toMs = minOf(endMs, nowMs)
    return Route.ExportRange(fromMs, if (toMs > fromMs) toMs else endMs)
}

/** The verdict level of a row. */
enum class RowLevel { BAD, WARN, INFO }

/** The level of a verdict. No verdict is Info. */
fun Verdict?.level(): RowLevel = when (this) {
    Verdict.LIKELY_ATTACK -> RowLevel.BAD
    Verdict.WORTH_A_LOOK -> RowLevel.WARN
    Verdict.INFO, null -> RowLevel.INFO
}

/**
 * One row of the event list: one event, or several repeats on one day folded into one.
 *
 * @property key a stable key for the list.
 * @property startMs the first event of the fold.
 * @property endMs the last event of the fold. For a gap, where the gap ends.
 * @property count the number of folded events, 1 or more.
 * @property incidentId the incident to open, or null.
 * @property gapOngoing true for a gap that has not ended.
 * @property gapResume true for the row where watching starts again after a gap.
 * @property change the change that NightJar made, for a change row.
 */
@Immutable
data class TimelineRow(
    val key: String,
    val kind: TimelineEventKind,
    val level: RowLevel,
    val simIndex: Int,
    val startMs: Long,
    val endMs: Long,
    val count: Int,
    val incidentId: Long?,
    val incidentType: IncidentType?,
    val towerName: String?,
    val fromNetType: NetType?,
    val toNetType: NetType?,
    val protectedByAction: Boolean,
    val arrivalMcc: String? = null,
    val arrivalPlace: String? = null,
    val towerNet: NetType? = null,
    val trust: TowerTrust? = null,
    val cellKey: String? = null,
    val change: ChangeEntry? = null,
    val gapOngoing: Boolean = false,
    val gapResume: Boolean = false,
) {
    /** True when the row belongs to the whole phone and not to one SIM. */
    val deviceWide: Boolean
        get() = simIndex < 0
}

/** One SIM of the window. */
@Immutable
data class SimInfo(val index: Int, val carrierName: String?)

/** One span of one network type. */
@Immutable
data class NetSpan(val startMs: Long, val endMs: Long, val netType: NetType)

/** One incident mark. [simIndex] is -1 for an incident of the whole phone. */
@Immutable
data class LaneMark(val atMs: Long, val simIndex: Int, val level: RowLevel, val type: IncidentType? = null)

/**
 * What the charts need of one day: the network spans of each SIM, the cell changes, the incident
 * marks and the times of NightJar changes.
 *
 * @property notEncrypted the time ranges of each SIM with the connection not encrypted, by SIM index.
 * @property encryptionSeen the SIM indexes for which the modem gave the encryption state that day.
 * @property notInstalled true for a day before the app was on this phone. It is not a gap.
 */
@Immutable
data class DayDigest(
    val day: LocalDate,
    val spans: Map<Int, List<NetSpan>>,
    val cellChangesMs: Map<Int, List<Long>>,
    val marks: List<LaneMark>,
    val changesMs: List<Long>,
    val notEncrypted: Map<Int, List<LongRange>> = emptyMap(),
    val encryptionSeen: Set<Int> = emptySet(),
    val notInstalled: Boolean = false,
) {
    /** The worst incident level of the day, or null for none. */
    val worst: RowLevel?
        get() = marks.map { it.level }.minByOrNull { it.ordinal }
}

/**
 * The time of one SIM on each network type, over the window, up to now. A SIM is never counted for
 * more time than the window holds.
 *
 * @property unknownMs observed time with no known network type.
 */
@Immutable
data class SimShare(
    val sim: SimInfo,
    val timeMs: Map<NetType, Long>,
    val unknownMs: Long,
)

/**
 * The kinds of stat tile. [WATCHED_CLEAR] is the watched time of a day with a gap and no incident,
 * next to [NOT_WATCHING].
 */
enum class TileKind { INCIDENTS, TWO_G, NEW_CELLS, NOT_WATCHING, WATCHED_CLEAR }

/**
 * One stat tile.
 *
 * @property value a count, or a time in milliseconds.
 * @property previous the same value for the range before, or null.
 * @property simIndex the SIM that the value belongs to, when the phone has more than one SIM and the
 *   value is per SIM. Null otherwise.
 */
@Immutable
data class TimelineTile(
    val kind: TileKind,
    val value: Long,
    val previous: Long? = null,
    val simIndex: Int? = null,
)

/** What the content area shows. */
sealed interface TimelineContent {
    /** The range is loading. */
    data object Loading : TimelineContent

    /** No timeline source on this build, or it failed. */
    data object Unavailable : TimelineContent

    /**
     * One range.
     *
     * @property days one digest per day of the window, in day order. Days after today are empty.
     * @property rows the events, newest first, at most [MAX_ROWS].
     * @property hiddenRows the number of events left out because of the cap.
     * @property notWatchingMs the time up to now in which NightJar could not see the modem.
     * @property watched true when NightJar saw the modem for some of the observed time.
     * @property changeTitleKeys the string resource name of the title of each feature, by feature ID.
     * @property notEncryptedMs the time of the shown SIMs with the connection not encrypted.
     * @property encryptionKnown true when the modem gave the encryption state of every shown SIM on
     *   every observed day. Only then can the screen say that no time was unencrypted.
     */
    @Immutable
    data class Ready(
        val today: LocalDate,
        val zone: ZoneId,
        val nowMs: Long,
        val sims: List<SimInfo>,
        val days: List<DayDigest>,
        val shares: List<SimShare>,
        val tiles: List<TimelineTile>,
        val rows: List<TimelineRow>,
        val hiddenRows: Int,
        val notWatchingMs: Long,
        val watched: Boolean,
        val changeTitleKeys: Map<String, String> = emptyMap(),
        val notEncryptedMs: Long = 0L,
        val encryptionKnown: Boolean = false,
    ) : TimelineContent

    companion object {
        /** The most event rows that the state holds. */
        const val MAX_ROWS: Int = 200
    }
}

/**
 * The one state of the screen. The controls and the window are in every state, so the user can always
 * change the range and the stepper always has its label.
 */
@Immutable
data class TimelineUiState(
    val controls: TimelineControls,
    val window: TimelineWindow,
    val content: TimelineContent,
) {
    /** True when the ready range has no event to list. */
    val empty: Boolean
        get() = (content as? TimelineContent.Ready)?.rows?.isEmpty() ?: false
}
