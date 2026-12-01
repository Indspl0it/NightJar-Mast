package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.detection.requireKnown
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.NetType
import java.time.LocalDate

/**
 * Reads the week summary for the week screen.
 *
 * @since apiLevel 1
 */
public interface WeekSummaryReader {
    /**
     * Emits the summary of the 7 days that start on [weekStart], in the device time zone, then a
     * new value each time the data changes. Days in the future have no segments and no marks.
     *
     * @since apiLevel 1
     */
    public fun week(weekStart: LocalDate): Flow<WeekSummary>
}

/**
 * One event tick on a day row of the week screen.
 *
 * @property atMs When the incident started, in UTC epoch milliseconds.
 * @property verdict The verdict of the incident.
 * @since apiLevel 1
 */
public data class EventMark(
    public val atMs: Long,
    public val verdict: Verdict,
) {
    init {
        require(atMs >= 0) { "An event time cannot be negative: $atMs" }
    }
}

/**
 * One day row of the week screen.
 *
 * @property day The day.
 * @property segments One row for the whole phone, not one row for each SIM. Each segment holds the
 *   lowest network type that any SIM with service used at that time, in the order GSM, UMTS, LTE,
 *   then 5G (lowest first). Time when no SIM had service is [NetType.NET_TYPE_NONE]. Time when the
 *   app could not see the modem has no segment. Segments are in time order, with no overlap.
 * @property marks The incident ticks of the day, in time order.
 * @since apiLevel 1
 */
public data class WeekDay(
    public val day: LocalDate,
    public val segments: List<NetSegment>,
    public val marks: List<EventMark>,
) {
    init {
        requireOrdered(segments.map { it.span }, "Network type segments")
        marks.zipWithNext().forEach { (a, b) ->
            require(b.atMs >= a.atMs) { "Event marks must be in time order." }
        }
    }
}

/**
 * The counts of one week.
 *
 * @property attacksBlocked The number of threats that a protective action stopped.
 * @property worthALook The number of incidents with the verdict "suspicious".
 * @property newTowers The number of towers that the phone saw for the first time.
 * @since apiLevel 1
 */
public data class WeekCounts(
    public val attacksBlocked: Int,
    public val worthALook: Int,
    public val newTowers: Int,
) {
    init {
        require(attacksBlocked >= 0 && worthALook >= 0 && newTowers >= 0) {
            "Week counts cannot be negative."
        }
    }
}

/**
 * The time that the SIMs spent on one network type in one week.
 *
 * @property netType The network type.
 * @property durationMs The time in milliseconds.
 * @property sim The SIM that spent the time, or null when the producer cannot tell which SIM it
 *   was (a SIM that is in no slot now) or the value is for the week summary, which counts all SIMs.
 *   The map and range readers never add the time of two known SIMs.
 * @since apiLevel 1
 */
public data class NetTypeTime(
    public val netType: NetType,
    public val durationMs: Long,
    public val sim: SimSlot? = null,
) {
    init {
        requireKnown(netType, "network type")
        require(durationMs >= 0) { "A duration cannot be negative: $durationMs" }
    }
}

/**
 * The summary of one week.
 *
 * @property weekStart The first day of the week.
 * @property days Exactly 7 day rows, one for each day from [weekStart], in day order.
 * @property counts The counts of this week.
 * @property previousCounts The counts of the week before, or null when there is no data for it.
 * @property timeOnNetwork The time on each network type, each network type at most once.
 * @property events The incidents of the week, in time order.
 * @property blindMs The time in the week when the app could not see the modem, in milliseconds.
 * @since apiLevel 1
 */
public data class WeekSummary(
    public val weekStart: LocalDate,
    public val days: List<WeekDay>,
    public val counts: WeekCounts,
    public val previousCounts: WeekCounts? = null,
    public val timeOnNetwork: List<NetTypeTime>,
    public val events: List<TimelineEvent>,
    public val blindMs: Long = 0,
) {
    init {
        require(days.size == DAYS_IN_WEEK) { "A week has $DAYS_IN_WEEK days: ${days.size}" }
        days.forEachIndexed { index, weekDay ->
            require(weekDay.day == weekStart.plusDays(index.toLong())) {
                "Day rows must be the 7 days from $weekStart, in order."
            }
        }
        require(timeOnNetwork.map { it.netType }.toSet().size == timeOnNetwork.size) {
            "Each network type appears once."
        }
        require(events.all { it.kind == TimelineEventKind.INCIDENT }) { "Week events are incidents." }
        events.zipWithNext().forEach { (a, b) ->
            require(b.atMs >= a.atMs) { "Events must be in time order." }
        }
        require(blindMs >= 0) { "A duration cannot be negative: $blindMs" }
    }

    /**
     * The share of time on [netType], from 0.0 to 1.0. Null when the week has no recorded time.
     *
     * @since apiLevel 1
     */
    public fun shareOf(netType: NetType): Double? {
        // Saturating sum: a week of durations cannot reach Long.MAX_VALUE, but bad data must not wrap.
        val total = timeOnNetwork.fold(0L) { sum, item ->
            if (sum > Long.MAX_VALUE - item.durationMs) Long.MAX_VALUE else sum + item.durationMs
        }
        if (total == 0L) return null
        val part = timeOnNetwork.firstOrNull { it.netType == netType }?.durationMs ?: 0L
        return part.toDouble() / total.toDouble()
    }

    private companion object {
        const val DAYS_IN_WEEK: Int = 7
    }
}
