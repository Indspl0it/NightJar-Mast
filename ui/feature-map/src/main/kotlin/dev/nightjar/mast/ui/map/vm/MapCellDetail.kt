package dev.nightjar.mast.ui.map.vm

import androidx.compose.runtime.Immutable
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TowerDetail
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The history of the selected cell for the selection card: when the phone first and last saw it,
 * and how many times a SIM used it on each day of the range.
 *
 * @property cellKey The cell that this detail belongs to.
 * @property firstSeenMs The first sighting, or null when not known.
 * @property lastSeenMs The last sighting, or null when not known.
 * @property days The local days of the range, oldest first.
 * @property usesPerDay The number of uses that started on each day of [days]. A use that started
 *   before the range counts on the first day.
 */
@Immutable
data class MapCellDetail(
    val cellKey: String,
    val firstSeenMs: Long?,
    val lastSeenMs: Long?,
    val days: List<LocalDate>,
    val usesPerDay: List<Int>,
) {
    init {
        require(days.size == usesPerDay.size) { "One use count for each day." }
    }

    /** The number of uses in the range. */
    val uses: Int
        get() = usesPerDay.sum()
}

/**
 * The card history of [detail] for the range [span] in [zone]. The first and last sighting come from
 * the stored record of the cell, else from its uses. A use counts once, on the day it started, or on
 * the first day of the range when it started before.
 */
internal fun cellDetailOf(detail: TowerDetail, span: TimeSpan, zone: ZoneId): MapCellDetail {
    val first = Instant.ofEpochMilli(span.startMs).atZone(zone).toLocalDate()
    val last = Instant.ofEpochMilli((span.endMs - 1).coerceAtLeast(span.startMs)).atZone(zone).toLocalDate()
    val days = generateSequence(first) { day -> day.plusDays(1).takeIf { !it.isAfter(last) } }
        .take(MAX_DAYS)
        .toList()
    val counts = IntArray(days.size)
    for (use in detail.uses) {
        if (use.span.endMs <= span.startMs || use.span.startMs >= span.endMs) continue
        val day = Instant.ofEpochMilli(maxOf(use.span.startMs, span.startMs)).atZone(zone).toLocalDate()
        val index = days.indexOf(day)
        if (index >= 0) counts[index]++
    }
    return MapCellDetail(
        cellKey = detail.tower.cellKey,
        firstSeenMs = detail.record?.firstSeenMs ?: detail.uses.minOfOrNull { it.span.startMs },
        lastSeenMs = detail.record?.lastSeenMs ?: detail.uses.maxOfOrNull { it.span.endMs },
        days = days,
        usesPerDay = counts.toList(),
    )
}

/** The longest range in days, with room for a daylight-saving change. */
private const val MAX_DAYS = 31
