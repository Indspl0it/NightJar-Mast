package dev.nightjar.mast.store.read.map

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.read.HexCell
import dev.nightjar.mast.core.api.read.HexLayer
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.MapPath
import dev.nightjar.mast.core.api.read.MapPathLimits
import dev.nightjar.mast.core.api.read.NetTypeTime
import dev.nightjar.mast.core.api.read.PathPoint
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.repo.RoomSampleStore
import nightjar.contract.v1.NetType

/**
 * The SIMs that the map reads know about. The wiring gives the SIM rows of the store and the
 * default data SIM.
 */
interface MapSimDirectory {
    /** The `sims` row id of the SIM in [slot] at [atMs], or null when no SIM row is known for it. */
    suspend fun simId(slot: SimSlot, atMs: Long): Long?

    /**
     * The ids of all known SIMs, the SIM that carries mobile data first. The order decides which
     * SIM gives the network type of a point on the path of the phone.
     */
    suspend fun simIds(): List<Long>

    /**
     * The slot of the SIM [simId], or null when the SIM is in no slot now or is not known. The hex
     * layer keeps the time of each SIM apart, and names a SIM by its slot.
     */
    suspend fun slotOf(simId: Long): SimSlot? = null
}

/** One own location fix joined to the serving state of one SIM at the fix time. */
internal data class JoinedFix(
    val tsMs: Long,
    val lat: Double,
    val lon: Double,
    val simId: Long,
    val netType: NetType,
    /** True when the cipher was on, false when it was off, null when not seen. */
    val encrypted: Boolean?,
    val cellKey: String?,
    /** The end of the serving state that the fix joined, [Long.MAX_VALUE] while it lasts. */
    val untilMs: Long,
)

/**
 * Reads where the phone went: the path (own location fixes joined to the serving state of the SIM)
 * and the hex layer (time on each network type in each hex cell). Read only. Positions stay on the
 * phone.
 *
 * The join of a fix:
 * - The network type and the cipher come from the network-type span of the SIM that holds the fix
 *   time. A fix in no span (no data) or in a "no service" span has no join for that SIM, so the
 *   map does not draw a network type that NightJar never saw.
 * - The serving cell comes from the span, or from the newest serving sample at or before the fix
 *   that is not older than the span.
 * - A fix with an accuracy worse than [MAX_ACCURACY_M] is left out: it would draw a jump.
 *
 * The path of the phone (no SIM given) takes the network type of the first SIM, in the order of
 * [MapSimDirectory.simIds], that has a join for the fix. The hex layer for all SIMs counts the time
 * of each SIM on its own network type and keeps the SIMs apart (an entry for each SIM slot), so the
 * time of a phone with two SIMs is never added into one number. The data SIM is the one that carries data now: the store does not record
 * which SIM carried data in the past.
 *
 * Reads go one day at a time, so a month of fixes is never in memory at once. A span that is still
 * open uses [livePath] and [liveHexes]: they append the new fixes and do not read the span again.
 *
 * @param locationAvailable Whether the phone allows location access now. With no access the path
 *   is empty and says so, and the screen shows cells at their saved positions.
 */
class MapPathQuery(
    private val locations: LocationDao,
    private val samples: SampleDao,
    private val sims: MapSimDirectory,
    private val nowMs: () -> Long,
    private val locationAvailable: () -> Boolean = { true },
) {

    /**
     * The path inside [span], oldest first, at most [MapPathLimits.MAX_POINTS] points.
     *
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE].
     */
    suspend fun path(span: TimeSpan, sim: SimSlot?): MapPath {
        if (sim != null) ReadLimits.oneSim(sim)
        if (!locationAvailable()) return MapPath(span, emptyList(), thinned = false, locationAvailable = false)
        val simIds = simsFor(span, sim)
        if (simIds.isEmpty()) return MapPath(span, emptyList())
        return fullPath(span, simIds).snapshot(span)
    }

    /**
     * The hex layer for [span]: the time on each network type in each hex cell, at most
     * [MapPathLimits.MAX_HEXES] cells. When there are more, the cells with the most time stay.
     *
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE].
     */
    suspend fun hexes(span: TimeSpan, sim: SimSlot?): HexLayer {
        if (sim != null) ReadLimits.oneSim(sim)
        if (!locationAvailable()) return HexLayer(cells = emptyList())
        val simIds = simsFor(span, sim)
        if (simIds.isEmpty()) return HexLayer(cells = emptyList())
        return fullHexes(span, simIds).snapshot(minOf(span.endMs, nowMs()), slotsOf(simIds))
    }

    /**
     * A path for a span that is still open. The first [LivePath.read] reads the whole span. Each
     * later read reads only the fixes after the newest fix that it holds and appends them. It reads
     * the whole span again when the SIMs change, when the location access comes back, and on the
     * first read of a new day of the span. A fix that arrives with a time before the newest fix
     * held shows after that full read.
     *
     * One collector owns the object and calls [LivePath.read] one call at a time.
     *
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE].
     */
    fun livePath(span: TimeSpan, sim: SimSlot?): LivePath {
        if (sim != null) ReadLimits.oneSim(sim)
        return LivePath(span, sim)
    }

    /**
     * A hex layer for a span that is still open, with the same reads as [livePath]. Each read also
     * reads again the end of the span of the last fix of each SIM, so the time of that fix stops
     * when its network type ends.
     *
     * @throws IllegalArgumentException when [sim] is [SimSlot.DEVICE].
     */
    fun liveHexes(span: TimeSpan, sim: SimSlot?): LiveHexes {
        if (sim != null) ReadLimits.oneSim(sim)
        return LiveHexes(span, sim)
    }

    /** See [livePath]. */
    inner class LivePath internal constructor(private val span: TimeSpan, private val sim: SimSlot?) {
        private var builder: PathBuilder? = null
        private var simIds: List<Long> = emptyList()
        private var day: Long = Long.MIN_VALUE
        private var last: MapPath? = null

        /** The path now. The same object as the last read when no fix came. */
        suspend fun read(): MapPath {
            if (!locationAvailable()) {
                builder = null
                last = null
                return MapPath(span, emptyList(), thinned = false, locationAvailable = false)
            }
            val ids = simsFor(span, sim)
            val today = dayOf(span, nowMs())
            val held = builder
            val previous = last
            if (held == null || previous == null || ids != simIds || today != day) {
                // All I/O first; the state changes only after it, so a failed or cancelled read
                // leaves the held path as it was.
                val fresh = if (ids.isEmpty()) PathBuilder() else fullPath(span, ids)
                val out = fresh.snapshot(span)
                builder = fresh
                simIds = ids
                day = today
                last = out
                return out
            }
            if (ids.isEmpty()) return previous
            val from = held.cursorMs
            if (from >= span.endMs) return previous
            val chunk = joinChunk(from, span.endMs, ids, withCells = true, firstSimOnly = true)
            chunk.lastFixMs?.let { held.cursorMs = maxOf(from, it + 1) }
            if (chunk.joins.isEmpty()) return previous
            for (joined in chunk.joins) held.add(joined)
            val out = held.snapshot(span)
            last = out
            return out
        }
    }

    /** See [liveHexes]. */
    inner class LiveHexes internal constructor(private val span: TimeSpan, private val sim: SimSlot?) {
        private var acc: HexAccumulator? = null
        private var simIds: List<Long> = emptyList()
        private var day: Long = Long.MIN_VALUE

        /** The hex layer now. */
        suspend fun read(): HexLayer {
            if (!locationAvailable()) {
                acc = null
                return HexLayer(cells = emptyList())
            }
            val ids = simsFor(span, sim)
            val now = nowMs()
            val today = dayOf(span, now)
            val held = acc
            if (held == null || ids != simIds || today != day) {
                val fresh = if (ids.isEmpty()) HexAccumulator() else fullHexes(span, ids)
                acc = fresh
                simIds = ids
                day = today
                return fresh.snapshot(minOf(span.endMs, now), slotsOf(ids))
            }
            if (ids.isEmpty()) return held.snapshot(minOf(span.endMs, now), emptyMap())
            val ends = held.lastFixes().associate { it.simId to spanEndOf(it) }
            val from = held.cursorMs
            val chunk = if (from < span.endMs) {
                joinChunk(from, span.endMs, ids, withCells = false, firstSimOnly = false)
            } else {
                Chunk(emptyList(), null)
            }
            held.updateEnds(ends)
            held.add(chunk.joins)
            chunk.lastFixMs?.let { held.cursorMs = maxOf(from, it + 1) }
            return held.snapshot(minOf(span.endMs, now), slotsOf(ids))
        }

        /** The end of the span that holds [fix] now, [Long.MAX_VALUE] while it lasts, or null when no span holds it. */
        private suspend fun spanEndOf(fix: JoinedFix): Long? {
            val end = fix.tsMs + 1
            val holder = spanAt(samples.spans(fix.simId, fix.tsMs, end).sortedBy { it.startMs }, fix.tsMs) ?: return null
            return holder.endMs ?: Long.MAX_VALUE
        }
    }

    private suspend fun fullPath(span: TimeSpan, simIds: List<Long>): PathBuilder {
        val builder = PathBuilder()
        builder.cursorMs = span.startMs
        forEachDay(span) { fromMs, toMs ->
            val chunk = joinChunk(fromMs, toMs, simIds, withCells = true, firstSimOnly = true)
            for (joined in chunk.joins) builder.add(joined)
            chunk.lastFixMs?.let { builder.cursorMs = maxOf(builder.cursorMs, it + 1) }
        }
        return builder
    }

    private suspend fun fullHexes(span: TimeSpan, simIds: List<Long>): HexAccumulator {
        val acc = HexAccumulator()
        acc.cursorMs = span.startMs
        forEachDay(span) { fromMs, toMs ->
            val chunk = joinChunk(fromMs, toMs, simIds, withCells = false, firstSimOnly = false)
            acc.add(chunk.joins)
            chunk.lastFixMs?.let { acc.cursorMs = maxOf(acc.cursorMs, it + 1) }
        }
        return acc
    }

    /**
     * The points of a path while it is built. Above [MAX_COLLECTED] points it keeps every other
     * point and from then on takes every second new point, so the density stays even over the path.
     */
    internal class PathBuilder {
        private var points = ArrayList<PathPoint>()
        private var stride = 1L
        private var seen = 0L
        private var halved = false

        /** The fixes before this time are read. */
        var cursorMs: Long = Long.MIN_VALUE

        fun add(joined: JoinedFix) {
            val take = seen % stride == 0L
            seen++
            if (!take) return
            points.add(
                PathPoint(
                    atMs = joined.tsMs,
                    lat = joined.lat,
                    lon = joined.lon,
                    netType = joined.netType,
                    encrypted = joined.encrypted,
                    cellKey = joined.cellKey,
                ),
            )
            if (points.size > MAX_COLLECTED) {
                // Keep every other point. The path stays in time order and the screen is told.
                points = ArrayList(points.filterIndexed { index, _ -> index % 2 == 0 })
                stride *= 2
                halved = true
            }
        }

        /** The path now, on a copy: the builder keeps adding to its own list after this. */
        fun snapshot(span: TimeSpan): MapPath {
            val out = if (points.size <= MapPathLimits.MAX_POINTS) points.toList() else thin(points, MapPathLimits.MAX_POINTS)
            return MapPath(span, out, thinned = halved || out.size < points.size)
        }
    }

    /**
     * The time on each network type in each hex cell while the layer is built. The last fix of each
     * SIM is held apart: its time runs to the next fix of that SIM, or to the end of the layer.
     */
    internal class HexAccumulator {
        /** The time of each cell: cell index, then SIM id, then the time on each network type. */
        private val grid = LinkedHashMap<Long, HashMap<Long, LongArray>>()
        private val previous = HashMap<Long, JoinedFix>()
        private var refLat: Int? = null
        private var dropped = false

        /** The fixes before this time are read. */
        var cursorMs: Long = Long.MIN_VALUE

        fun lastFixes(): Collection<JoinedFix> = previous.values

        /** Sets the span end of the last fix of each SIM in [ends]. A null end: no span holds the fix any more. */
        fun updateEnds(ends: Map<Long, Long?>) {
            for ((simId, end) in ends) {
                val fix = previous[simId] ?: continue
                previous[simId] = fix.copy(untilMs = end ?: fix.tsMs)
            }
        }

        fun add(joins: List<JoinedFix>) {
            if (joins.isEmpty()) return
            if (refLat == null) refLat = HexGrid.refLatOf(joins.map { it.lat }.average())
            for (joined in joins) {
                val before = previous[joined.simId]
                if (before != null) credit(before, joined.tsMs)
                previous[joined.simId] = joined
            }
        }

        private fun credit(fix: JoinedFix, untilMs: Long) {
            val (index, duration) = creditOf(fix, untilMs) ?: return
            val perSim = grid[index] ?: run {
                if (grid.size >= MAX_GRID_CELLS) {
                    dropped = true
                    return
                }
                HashMap<Long, LongArray>().also { grid[index] = it }
            }
            perSim.getOrPut(fix.simId) { LongArray(NET_TYPES.size) }[fix.netType.ordinal] += duration
        }

        private fun creditOf(fix: JoinedFix, untilMs: Long): Pair<Long, Long>? {
            val duration = minOf(untilMs, fix.untilMs, fix.tsMs + MAX_CREDIT_MS) - fix.tsMs
            if (duration <= 0) return null
            val lat = refLat ?: return null
            return HexGrid.cellOf(lat, fix.lat, fix.lon) to duration
        }

        /**
         * The layer with the last fix of each SIM counted to [endMs]. The held time does not change.
         * [slots] names the SIM of each SIM id: a SIM with no slot gets a null slot.
         */
        fun snapshot(endMs: Long, slots: Map<Long, SimSlot?>): HexLayer {
            val tail = HashMap<Long, HashMap<Long, LongArray>>()
            var tailDropped = false
            for (last in previous.values) {
                val (index, duration) = creditOf(last, endMs) ?: continue
                val perSim = tail[index] ?: run {
                    val held = grid[index]
                    if (held == null && grid.size + tail.size >= MAX_GRID_CELLS) {
                        tailDropped = true
                        null
                    } else {
                        HashMap<Long, LongArray>().also { copy ->
                            held?.forEach { (simId, times) -> copy[simId] = times.copyOf() }
                            tail[index] = copy
                        }
                    }
                } ?: continue
                perSim.getOrPut(last.simId) { LongArray(NET_TYPES.size) }[last.netType.ordinal] += duration
            }
            val ranked = (grid.keys + tail.keys)
                .map { index ->
                    val perSim = tail[index] ?: grid.getValue(index)
                    Triple(index, perSim, perSim.values.sumOf { it.sum() })
                }
                .filter { it.third > 0 }
            val kept = if (ranked.size > MapPathLimits.MAX_HEXES) {
                ranked.sortedByDescending { it.third }.take(MapPathLimits.MAX_HEXES)
            } else {
                ranked
            }
            val cells = kept.sortedBy { it.first }.map { (index, perSim, _) ->
                val centre = HexGrid.centerOf(index)
                HexCell(
                    gridIndex = index,
                    centre = MapPosition(centre.lat, centre.lon),
                    corners = HexGrid.cornersOf(index).map { MapPosition(it.lat, it.lon) },
                    timeByNetType = timesBySlot(perSim, slots),
                )
            }
            return HexLayer(cells = cells, thinned = dropped || tailDropped || kept.size < ranked.size)
        }

        /** The time of one cell by SIM slot and network type. SIM ids of one slot add up: one SIM holds a slot at a time. */
        private fun timesBySlot(perSim: Map<Long, LongArray>, slots: Map<Long, SimSlot?>): List<NetTypeTime> {
            val sums = HashMap<Pair<SimSlot?, NetType>, Long>()
            for ((simId, times) in perSim) {
                val slot = slots[simId]
                for (i in NET_TYPES.indices) {
                    if (times[i] > 0) sums.merge(slot to NET_TYPES[i], times[i], Long::plus)
                }
            }
            return sums.entries
                .sortedWith(compareBy({ it.key.first?.index ?: Int.MAX_VALUE }, { it.key.second.ordinal }))
                .map { NetTypeTime(it.key.second, it.value, it.key.first) }
        }
    }

    /** The slot of each SIM id of [simIds], by the SIM directory. */
    private suspend fun slotsOf(simIds: List<Long>): Map<Long, SimSlot?> =
        simIds.associateWith { sims.slotOf(it) }

    /** The SIM ids that a read of [sim] uses, in the order of the join. */
    private suspend fun simsFor(span: TimeSpan, sim: SimSlot?): List<Long> {
        if (sim == null) return sims.simIds()
        val id = sims.simId(sim, maxOf(span.startMs, span.endMs - 1)) ?: return emptyList()
        return listOf(id)
    }

    private suspend fun forEachDay(span: TimeSpan, block: suspend (fromMs: Long, toMs: Long) -> Unit) {
        var start = span.startMs
        while (start < span.endMs) {
            val end = minOf(span.endMs, saturatingAdd(start, DAY_MS))
            block(start, end)
            start = end
        }
    }

    /** The joins of one read, and the time of the newest fix read (also one that did not join), or null when none. */
    internal class Chunk(val joins: List<JoinedFix>, val lastFixMs: Long?)

    /**
     * The fixes in `[fromMs, toMs)` that join the serving state of a SIM. With [firstSimOnly] a fix
     * joins the first SIM of [simIds] that has a state for it, and gives one row. Otherwise a fix
     * gives one row for each SIM that has a state for it.
     */
    private suspend fun joinChunk(
        fromMs: Long,
        toMs: Long,
        simIds: List<Long>,
        withCells: Boolean,
        firstSimOnly: Boolean,
    ): Chunk {
        val all = locations.fixes(fromMs, toMs)
        val lastFixMs = all.maxOfOrNull { it.tsMs }
        val fixes = all.filter(::usable)
        if (fixes.isEmpty()) return Chunk(emptyList(), lastFixMs)
        val perSim = simIds.map { simId ->
            val spans = samples.spans(simId, fromMs, toMs).sortedBy { it.startMs }
            val steps = if (withCells) stepsFor(simId, fixes, spans) else emptyList()
            Triple(simId, spans, steps)
        }
        val out = ArrayList<JoinedFix>(fixes.size)
        for (fix in fixes) {
            for ((simId, spans, steps) in perSim) {
                val joined = joinFix(fix, simId, spans, steps) ?: continue
                out += joined
                if (firstSimOnly) break
            }
        }
        return Chunk(out, lastFixMs)
    }

    /**
     * The samples that name the serving cell for the fixes whose net type span has no cell: for each
     * such fix the newest sample of [simId] at or before the fix time, one indexed row each, in time
     * order. A fix inside a span that names its cell needs no sample, so a day of samples is never
     * read to join a few hundred fixes. For each fix the newest entry at or before its time is the
     * same sample that the whole day would give.
     */
    private suspend fun stepsFor(simId: Long, fixes: List<LocationFixRow>, spans: List<NetTypeSpanRow>): List<CellSampleRow> {
        val times = fixes.asSequence()
            .filter { fix -> spanAt(spans, fix.tsMs)?.let { it.cellKey == null } == true }
            .map { it.tsMs }
            .distinct()
            .toList()
        if (times.isEmpty()) return emptyList()
        val found = LinkedHashMap<Pair<Long, Long>, CellSampleRow>()
        for (tsMs in times) {
            val row = samples.lastSampleBefore(simId, saturatingAdd(tsMs, 1L)) ?: continue
            found[row.tsMs to row.id] = row
        }
        return found.values.sortedBy { it.tsMs }
    }

    private fun usable(fix: LocationFixRow): Boolean =
        fix.lat.isFinite() && fix.lat in -90.0..90.0 &&
            fix.lon.isFinite() && fix.lon in -180.0..180.0 &&
            (fix.accM == null || fix.accM <= MAX_ACCURACY_M)

    internal companion object {
        /** The worst accuracy of a fix that the path uses, in metres. */
        const val MAX_ACCURACY_M: Double = 500.0

        /** One read covers one day. */
        const val DAY_MS: Long = 24L * 60 * 60 * 1000

        /** The path keeps at most this many points while it is built; then every other point goes. */
        const val MAX_COLLECTED: Int = 100_000

        /** The most time that one fix counts for in the hex layer: the next fix may be far away. */
        const val MAX_CREDIT_MS: Long = 10L * 60 * 1000

        /** A sample may come this long before the span that it belongs to. */
        const val SPAN_SLACK_MS: Long = 5_000L

        /** The hex layer holds at most this many cells while it is built; a new cell after that is counted as dropped. */
        const val MAX_GRID_CELLS: Int = 20_000

        private val NET_TYPES: List<NetType> = NetType.entries.toList()

        /**
         * The join of one [fix] to the serving state of [simId]: [spans] and [steps] are in time
         * order. Null when the SIM had no serving state at the fix time.
         */
        fun joinFix(
            fix: LocationFixRow,
            simId: Long,
            spans: List<NetTypeSpanRow>,
            steps: List<CellSampleRow>,
        ): JoinedFix? {
            val span = spanAt(spans, fix.tsMs) ?: return null
            val netType = RoomSampleStore.netTypeOf(span.netType, span.nrState) ?: return null
            val cellKey = (span.cellKey ?: stepCell(steps, fix.tsMs, span))?.takeIf { CellKeys.isValid(it) }
            return JoinedFix(
                tsMs = fix.tsMs,
                lat = fix.lat,
                lon = fix.lon,
                simId = simId,
                netType = netType,
                encrypted = when (span.cipher) {
                    "on" -> true
                    "off" -> false
                    else -> null
                },
                cellKey = cellKey,
                untilMs = span.endMs ?: Long.MAX_VALUE,
            )
        }

        /** The span that holds [tsMs] (start included, end excluded), or null. */
        fun spanAt(spans: List<NetTypeSpanRow>, tsMs: Long): NetTypeSpanRow? {
            var low = 0
            var high = spans.size - 1
            var found = -1
            while (low <= high) {
                val mid = (low + high) ushr 1
                if (spans[mid].startMs <= tsMs) {
                    found = mid
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            val span = spans.getOrNull(found) ?: return null
            val end = span.endMs ?: Long.MAX_VALUE
            return if (tsMs < end) span else null
        }

        /** The cell of the newest sample at or before [tsMs] that is not older than [span], or null. */
        private fun stepCell(steps: List<CellSampleRow>, tsMs: Long, span: NetTypeSpanRow): String? {
            var low = 0
            var high = steps.size - 1
            var found = -1
            while (low <= high) {
                val mid = (low + high) ushr 1
                if (steps[mid].tsMs <= tsMs) {
                    found = mid
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            val sample = steps.getOrNull(found) ?: return null
            return if (sample.tsMs >= span.startMs - SPAN_SLACK_MS) sample.cellKey else null
        }

        /** [points] reduced to at most [max] points, evenly, with the first and the last point kept. */
        fun <T> thin(points: List<T>, max: Int): List<T> {
            if (points.size <= max) return points
            if (max <= 1) return points.take(max)
            val last = (points.size - 1).toLong()
            return List(max) { i -> points[(i * last / (max - 1)).toInt()] }
        }

        /** The day of the span that [nowMs] is in, counted from the span start. */
        fun dayOf(span: TimeSpan, nowMs: Long): Long = Math.floorDiv(nowMs - span.startMs, DAY_MS)

        private fun saturatingAdd(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }
}
