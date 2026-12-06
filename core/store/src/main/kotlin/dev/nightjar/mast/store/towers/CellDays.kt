package dev.nightjar.mast.store.towers

import dev.nightjar.mast.store.api.CellSightingRow
import java.time.Instant
import java.time.ZoneId

/**
 * The calendar days of cell sightings, for the `cell_days` table. A day is the local calendar day in
 * the time zone of the phone when the sighting is stored, so a sighting at 23:55 and one at 00:05
 * are two days. Pure, for tests.
 */
object CellDays {
    /** The day number (since 1970-01-01) of [tsMs] in [zone]. A negative time counts as the epoch. */
    fun epochDayOf(tsMs: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(tsMs.coerceAtLeast(0L)).atZone(zone).toLocalDate().toEpochDay()

    /**
     * One [CellDayEntity] for each cell and day of [rows], with the earliest time of that day. A
     * sighting with a blank cell key is left out: it names no cell.
     */
    fun daysOf(rows: List<CellSightingRow>, zone: ZoneId): List<CellDayEntity> {
        val first = LinkedHashMap<Pair<String, Long>, Long>()
        for (row in rows) {
            if (row.cellKey.isBlank()) continue
            val key = row.cellKey to epochDayOf(row.tsMs, zone)
            val prior = first[key]
            if (prior == null || row.tsMs < prior) first[key] = row.tsMs
        }
        return first.map { (key, tsMs) -> CellDayEntity(cellKey = key.first, day = key.second, tsMs = tsMs.coerceAtLeast(0L)) }
    }
}
