package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.detection.Verdict
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate

/**
 * Reads the summary of a run of days for the Timeline 7-day and 30-day ranges and the Status
 * "last 7 days" block.
 *
 * It replaces the one-week reader for new screens. [WeekSummaryReader] stays for the old week
 * screen. Each function emits the current value first, then a new value each time the data changes.
 *
 * @since apiLevel 1
 */
public interface RangeSummaryReader {

    /**
     * Emits the summary of [days] days that start on [from]. The summary also holds the totals of
     * the [days] days before [from], so that the screen can show the change.
     *
     * A day with no data is in the summary as a day that was not monitored.
     *
     * @throws IllegalArgumentException when [days] is less than 1 or more than [ReadLimits.MAX_DAYS].
     * @since apiLevel 1
     */
    public fun summary(from: LocalDate, days: Int): Flow<RangeSummary>
}

/**
 * One day in a [RangeSummary].
 *
 * @property day The day, in the device time zone.
 * @property monitored False when the app did not monitor any time of the day.
 * @property verdict The strongest verdict of an incident on the day, or null when there is none.
 *   A day that was not monitored has no verdict.
 * @property incidentCount The number of incidents that started on the day.
 * @property changeCount The number of changes that NightJar made on the day.
 * @property newCells The number of cells that the app saw for the first time on the day.
 * @property timeOnNetwork The time on each network type of each SIM, each pair at most once. The
 *   time of two SIMs is never added.
 * @since apiLevel 1
 */
public data class RangeDay(
    public val day: LocalDate,
    public val monitored: Boolean,
    public val verdict: Verdict? = null,
    public val incidentCount: Int = 0,
    public val changeCount: Int = 0,
    public val newCells: Int = 0,
    public val timeOnNetwork: List<NetTypeTime> = emptyList(),
) {
    init {
        require(monitored || (verdict == null && incidentCount == 0)) { "A day with no monitoring has no incident." }
        require(incidentCount >= 0 && changeCount >= 0 && newCells >= 0) { "Counts cannot be negative." }
        require((verdict == null) == (incidentCount == 0)) { "A day has a verdict when and only when it has an incident." }
        require(timeOnNetwork.map { it.sim to it.netType }.toSet().size == timeOnNetwork.size) {
            "Each SIM and network type pair appears once."
        }
    }
}

/**
 * The totals of a run of days.
 *
 * @property incidents The number of incidents.
 * @property changes The number of changes that NightJar made.
 * @property newCells The number of new cells.
 * @property timeOnNetwork The time on each network type of each SIM, each pair at most once. The
 *   time of two SIMs is never added.
 * @property blindMs The time when the app could not see the modem, in milliseconds.
 * @since apiLevel 1
 */
public data class RangeTotals(
    public val incidents: Int = 0,
    public val changes: Int = 0,
    public val newCells: Int = 0,
    public val timeOnNetwork: List<NetTypeTime> = emptyList(),
    public val blindMs: Long = 0,
) {
    init {
        require(incidents >= 0 && changes >= 0 && newCells >= 0) { "Counts cannot be negative." }
        require(blindMs >= 0) { "A duration cannot be negative: $blindMs" }
        require(timeOnNetwork.map { it.sim to it.netType }.toSet().size == timeOnNetwork.size) {
            "Each SIM and network type pair appears once."
        }
    }
}

/**
 * The summary of a run of days.
 *
 * @property from The first day.
 * @property days One entry for each day from [from], in day order, each day once.
 * @property totals The totals of [days].
 * @property previous The totals of the same number of days before [from], or null when the app
 *   has no data for them.
 * @since apiLevel 1
 */
public data class RangeSummary(
    public val from: LocalDate,
    public val days: List<RangeDay>,
    public val totals: RangeTotals,
    public val previous: RangeTotals? = null,
) {
    init {
        require(days.isNotEmpty()) { "A range has at least 1 day." }
        require(days.size <= ReadLimits.MAX_DAYS) { "A range can cover ${ReadLimits.MAX_DAYS} days or less." }
        days.forEachIndexed { index, rangeDay ->
            require(rangeDay.day == from.plusDays(index.toLong())) { "Day rows must be consecutive from $from." }
        }
    }

    /**
     * The last day of the range.
     *
     * @since apiLevel 1
     */
    public val to: LocalDate
        get() = days.last().day
}
