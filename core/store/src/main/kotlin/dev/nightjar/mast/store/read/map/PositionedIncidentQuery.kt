package dev.nightjar.mast.store.read.map

import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentPositionSource
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.PositionedIncident
import dev.nightjar.mast.core.api.read.PositionedIncidents
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.IncidentDao
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.LocationFixRow
import kotlin.math.abs

/**
 * The incidents of a span, each with the place where it happened. Read only.
 *
 * The position of an incident:
 * 1. the fix of the phone that is nearest in time to the start of the incident, when it is within
 *    [FIX_WINDOW_MS] and not worse than [MAX_ACCURACY_M] (this is where the phone was);
 * 2. otherwise the saved position of the primary cell of the incident, if the cell has one;
 * 3. otherwise the incident has no position and is not in the result. The Incidents list of the
 *    screen still shows it, from the incident reader.
 *
 * At most [ReadLimits.MAX_ITEMS] incidents, newest first. A span with more incidents gives the
 * newest ones, and [PositionedIncidents.dropped] counts the rest.
 */
class PositionedIncidentQuery(
    private val incidents: IncidentDao,
    private val locations: LocationDao,
    private val cells: CellDao,
) {

    /** The incidents that started in [span], with a position. */
    suspend fun incidents(span: TimeSpan): PositionedIncidents {
        // The range, the order and the limit run in SQL: a span with thousands of incidents reads
        // only the newest ones, and a count tells how many were left out.
        val kept = incidents.incidentsOpenedBetween(span.startMs, span.endMs, ReadLimits.MAX_ITEMS)
        if (kept.isEmpty()) return PositionedIncidents(emptyList(), withoutPosition = 0, dropped = 0)
        val dropped = (incidents.countOpenedBetween(span.startMs, span.endMs) - kept.size).coerceAtLeast(0)
        val fixes = FixIndex.read(locations, kept.map { it.openedMs })
        // The cells that an incident without a close fix falls back to, read in one batch.
        val fallbackKeys = kept.filter { fixes.nearest(it.openedMs) == null }.mapNotNull { it.primaryCellKey }
        val cellRows = if (fallbackKeys.isEmpty()) emptyMap() else cells.cellsByKeys(fallbackKeys)
        val out = ArrayList<PositionedIncident>(kept.size)
        var without = 0
        for (row in kept) {
            val positioned = positionOf(row, fixes.nearest(row.openedMs)) { key -> cellRows[key] }
            if (positioned == null) without++ else out += positioned
        }
        return PositionedIncidents(out, withoutPosition = without, dropped = dropped)
    }

    private fun positionOf(row: IncidentRow, fix: LocationFixRow?, cellOf: (String) -> CellRow?): PositionedIncident? {
        val verdict = Verdict.fromCode(row.verdict) ?: Verdict.INFO
        if (fix != null) {
            return PositionedIncident(
                incidentId = row.id,
                kind = row.kind,
                verdict = verdict,
                openedMs = row.openedMs,
                position = MapPosition(fix.lat, fix.lon),
                accuracyM = fix.accM?.let(::roundUpM),
                source = IncidentPositionSource.PHONE_FIX,
            )
        }
        val key = row.primaryCellKey ?: return null
        val cell = cellOf(key) ?: return null
        val lat = cell.approxLat ?: return null
        val lon = cell.approxLon ?: return null
        if (!lat.isFinite() || lat !in -90.0..90.0 || !lon.isFinite() || lon !in -180.0..180.0) return null
        return PositionedIncident(
            incidentId = row.id,
            kind = row.kind,
            verdict = verdict,
            openedMs = row.openedMs,
            position = MapPosition(lat, lon),
            accuracyM = cell.approxAccM?.let(::roundUpM),
            source = IncidentPositionSource.CELL,
        )
    }

    /**
     * The usable fixes around a set of incident times, read once for each group of close times and
     * matched by binary search, instead of one read for each incident. A group is a run of incident
     * times whose windows touch, so a read never spans a long quiet gap.
     */
    internal class FixIndex private constructor(private val fixes: List<LocationFixRow>) {

        /**
         * The usable fix nearest in time to [atMs] inside the window `[atMs - FIX_WINDOW_MS, atMs + FIX_WINDOW_MS)`,
         * or null. On a tie the earlier fix wins.
         */
        fun nearest(atMs: Long): LocationFixRow? {
            val from = (atMs - FIX_WINDOW_MS).coerceAtLeast(0L)
            val to = if (atMs > Long.MAX_VALUE - FIX_WINDOW_MS) Long.MAX_VALUE else atMs + FIX_WINDOW_MS
            // The first fix at or after the time.
            var low = 0
            var high = fixes.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (fixes[mid].tsMs < atMs) low = mid + 1 else high = mid
            }
            val before = fixes.getOrNull(low - 1)?.takeIf { it.tsMs >= from && it.tsMs < to }
            val after = fixes.getOrNull(low)?.takeIf { it.tsMs >= from && it.tsMs < to }
            return when {
                before == null -> after
                after == null -> before
                abs(after.tsMs - atMs) < abs(before.tsMs - atMs) -> after
                else -> before
            }
        }

        companion object {
            suspend fun read(locations: LocationDao, times: List<Long>): FixIndex {
                val sorted = times.sorted()
                val windows = ArrayList<LongArray>()
                for (at in sorted) {
                    val from = (at - FIX_WINDOW_MS).coerceAtLeast(0L)
                    val to = if (at > Long.MAX_VALUE - FIX_WINDOW_MS) Long.MAX_VALUE else at + FIX_WINDOW_MS
                    val last = windows.lastOrNull()
                    if (last != null && from <= last[1]) {
                        if (to > last[1]) last[1] = to
                    } else {
                        windows += longArrayOf(from, to)
                    }
                }
                val all = ArrayList<LocationFixRow>()
                for (window in windows) {
                    all += locations.fixes(window[0], window[1]).filter(::usable)
                }
                return FixIndex(all.sortedBy { it.tsMs })
            }

            private fun usable(it: LocationFixRow): Boolean =
                it.lat.isFinite() && it.lat in -90.0..90.0 && it.lon.isFinite() && it.lon in -180.0..180.0 &&
                    (it.accM == null || it.accM <= MAX_ACCURACY_M)
        }
    }

    private fun roundUpM(value: Double): Int? =
        if (value.isFinite() && value >= 0) kotlin.math.ceil(value).coerceAtMost(Int.MAX_VALUE.toDouble()).toInt() else null

    companion object {
        /** A fix counts for an incident when it is at most this far from the start in time. */
        const val FIX_WINDOW_MS: Long = 10L * 60 * 1000

        /** The worst accuracy of a fix that places an incident, in metres. */
        const val MAX_ACCURACY_M: Double = 500.0
    }
}
