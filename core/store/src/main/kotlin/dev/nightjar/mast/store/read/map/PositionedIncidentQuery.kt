package dev.nightjar.mast.store.read.map

import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentPositionSource
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.PositionedIncident
import dev.nightjar.mast.core.api.read.PositionedIncidents
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.store.api.CellDao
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
        val rows = incidents.incidentsBetween(span.startMs, span.endMs)
            .filter { it.openedMs >= span.startMs && it.openedMs < span.endMs }
            .sortedWith(compareByDescending<IncidentRow> { it.openedMs }.thenByDescending { it.id })
        val kept = rows.take(ReadLimits.MAX_ITEMS)
        val out = ArrayList<PositionedIncident>(kept.size)
        var without = 0
        for (row in kept) {
            val positioned = positionOf(row)
            if (positioned == null) without++ else out += positioned
        }
        return PositionedIncidents(out, withoutPosition = without, dropped = rows.size - kept.size)
    }

    private suspend fun positionOf(row: IncidentRow): PositionedIncident? {
        val verdict = Verdict.fromCode(row.verdict) ?: Verdict.INFO
        nearestFix(row.openedMs)?.let { fix ->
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
        val cell = cells.cell(key) ?: return null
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

    private suspend fun nearestFix(atMs: Long): LocationFixRow? {
        val from = (atMs - FIX_WINDOW_MS).coerceAtLeast(0L)
        val to = if (atMs > Long.MAX_VALUE - FIX_WINDOW_MS) Long.MAX_VALUE else atMs + FIX_WINDOW_MS
        return locations.fixes(from, to)
            .filter {
                it.lat.isFinite() && it.lat in -90.0..90.0 && it.lon.isFinite() && it.lon in -180.0..180.0 &&
                    (it.accM == null || it.accM <= MAX_ACCURACY_M)
            }
            .minByOrNull { abs(it.tsMs - atMs) }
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
