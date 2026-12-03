package dev.nightjar.mast.app.wiring.readers

import dev.nightjar.mast.app.wiring.readmodels.LiveRadioState
import dev.nightjar.mast.app.wiring.readmodels.readsOnChange
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.read.EventMark
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.JournalReader
import dev.nightjar.mast.core.api.read.NetSegment
import dev.nightjar.mast.core.api.read.NetTypeTime
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.WeekCounts
import dev.nightjar.mast.core.api.read.WeekDay
import dev.nightjar.mast.core.api.read.WeekSummary
import dev.nightjar.mast.core.api.read.WeekSummaryReader
import dev.nightjar.mast.core.api.store.CellStore
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.store.radio.TableChanges
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import nightjar.contract.v1.NetType
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** A list limit in the read range: at least 1, at most [ReadLimits.MAX_ITEMS]. */
internal fun boundedLimit(limit: Int): Int = limit.coerceIn(1, ReadLimits.MAX_ITEMS)

/**
 * [IncidentReader] on the incident store, read again when the incident tables change (the store
 * tells the app, no timer). Lists are newest first and at most [ReadLimits.MAX_ITEMS] long. A failed
 * read emits nothing, never an empty list.
 */
class StoreIncidentReader(
    private val incidents: IncidentStore,
    private val clock: () -> Long,
    private val changes: TableChanges,
    private val context: CoroutineContext = EmptyCoroutineContext,
) : IncidentReader {
    override fun incident(id: IncidentId): Flow<Incident?> =
        changes.readsOnChange(ReadTables.INCIDENT, context = context) { incidents.get(id) }

    override fun incidents(span: TimeSpan): Flow<List<Incident>> =
        changes.readsOnChange(ReadTables.INCIDENT, context = context) {
            newestFirst(incidents.list(span.startMs, span.endMs, ReadLimits.MAX_ITEMS))
        }

    override fun recent(limit: Int): Flow<List<Incident>> =
        changes.readsOnChange(ReadTables.INCIDENT, context = context) {
            newestFirst(incidents.list(0L, clock().coerceAtLeast(0L), boundedLimit(limit))).take(boundedLimit(limit))
        }

    companion object {
        internal fun newestFirst(list: List<Incident>): List<Incident> =
            list.distinctBy { it.id }.sortedWith(compareByDescending<Incident> { it.startEpochMs }.thenByDescending { it.id.value })
    }
}

/**
 * [JournalReader] on the journal store. A record is revertible when it is committed, is not a
 * revert itself and no later record reverts it.
 */
class StoreJournalReader(
    private val journal: JournalStore,
    private val incidents: IncidentStore,
    private val changes: TableChanges,
) : JournalReader {
    override fun recent(limit: Int): Flow<List<JournalRecord>> =
        journal.observe(boundedLimit(limit)).catch { }.distinctUntilChanged()

    override fun transaction(id: TxnId): Flow<JournalRecord?> =
        changes.readsOnChange(ReadTables.JOURNAL) { journal.get(id) }

    override fun forIncident(id: IncidentId): Flow<List<JournalRecord>> = changes.readsOnChange(ReadTables.JOURNAL) {
        val incident = incidents.get(id)
        incident?.actionsTaken.orEmpty().distinct().take(ReadLimits.MAX_ITEMS).mapNotNull { journal.get(it) }
    }

    override fun revertible(): Flow<List<JournalRecord>> =
        journal.observe(ReadLimits.MAX_ITEMS).map(::revertibleOf).catch { }.distinctUntilChanged()

    companion object {
        /** The committed records that are not reverts and that no record in [records] reverts. */
        internal fun revertibleOf(records: List<JournalRecord>): List<JournalRecord> {
            val reverted = records.mapNotNull { it.revertOf }.toSet()
            return records.filter { it.state == JournalState.COMMITTED && it.revertOf == null && it.txnId !in reverted }
        }
    }
}

/**
 * [WeekSummaryReader] on the stored samples, incidents and cell sightings.
 *
 * - Each day: the network type segments of the first SIM with samples, and a mark for each
 *   incident that started that day.
 * - Counts: threats with a protective action, "suspicious" incidents, and cells first seen
 *   this week (at most [MAX_NEW_TOWER_CHECKS] cells checked). The previous week is not counted:
 *   it stays unknown.
 * - Time on each network type and the blind time come from the same segments.
 * - The week is read when it is collected, when a table that it reads changes, and at each
 *   [refreshOn] event (the open end of today moves with the clock). No timer runs.
 */
class StoreWeekSummaryReader(
    private val samples: SampleStore,
    private val incidents: IncidentStore,
    private val cells: CellStore,
    private val radio: LiveRadioState,
    private val zone: () -> ZoneId,
    private val clock: () -> Long,
    private val changes: TableChanges,
    private val refreshOn: Flow<Unit>,
    private val blindSpans: BlindSpans = NO_BLIND_SPANS,
    private val readContext: CoroutineContext = EmptyCoroutineContext,
) : WeekSummaryReader {
    override fun week(weekStart: LocalDate): Flow<WeekSummary> {
        // One cache per collector: a day that is over does not change, so it is read once.
        val cache = WeekCache()
        // A failed read emits nothing that round, so a failure never reads as "nothing happened".
        return changes.readsOnChange(ReadTables.WEEK, refreshOn, readContext) { readWeek(weekStart, cache) }
    }

    /** What one finished day gives: its network segments, its blind time and the cells it saw. */
    private class DayRead(val segments: List<NetSegment>, val blindMs: Long, val keys: List<String>)

    /** The finished days and the first sighting of each cell, kept between refreshes. */
    private class WeekCache {
        var zone: ZoneId? = null
        val days = HashMap<LocalDate, DayRead>()
        val firstSeen = HashMap<String, Long?>()
    }

    private suspend fun readDay(day: LocalDate, z: ZoneId, now: Long, sims: List<SimSlot>): DayRead {
        val fromMs = dayStartMs(day, z)
        val toMs = minOf(dayStartMs(day.plusDays(1), z), now).coerceAtLeast(fromMs)
        var segments: List<NetSegment> = emptyList()
        var blindMs = 0L
        val keys = LinkedHashSet<String>()
        if (toMs > fromMs) {
            for (sim in sims) {
                val list = samples.changeSamples(sim, fromMs, toMs).filter { it.tsMs in fromMs until toMs }.sortedBy { it.tsMs }
                list.forEach { sample -> sample.cellKey?.let { if (keys.size < MAX_NEW_TOWER_CHECKS) keys += it } }
                if (segments.isNotEmpty()) continue
                // The sample before the day still holds at its start.
                val carried = samples.carriedIn(sim, fromMs)?.copy(tsMs = fromMs)
                val track = listOfNotNull(carried) + list
                if (track.isEmpty()) continue
                segments = buildTrack(sim, track, toMs).track.segments
                // Gaps overlap (per SIM and device-wide), so merge them first: each blind moment counts once.
                blindMs = mergeSpans(blindSpans(fromMs, toMs).mapNotNull { clip(it, fromMs, toMs) }).sumOf { it.durationMs }
            }
        }
        return DayRead(segments, blindMs, keys.toList())
    }

    private suspend fun readWeek(weekStart: LocalDate, cache: WeekCache): WeekSummary {
        val z = zone()
        val now = clock()
        if (cache.zone != z) {
            cache.days.clear()
            cache.zone = z
        }
        val weekFromMs = dayStartMs(weekStart, z)
        val weekToMs = minOf(dayStartMs(weekStart.plusDays(DAYS), z), now).coerceAtLeast(weekFromMs)
        val sims = historySims(radio)
        val days = ArrayList<WeekDay>()
        val time = LinkedHashMap<NetType, Long>()
        var blindMs = 0L
        val keys = LinkedHashSet<String>()
        val weekIncidents = incidents.listSummaries(weekFromMs, weekToMs, ReadLimits.MAX_ITEMS)
            .filter { it.startEpochMs in weekFromMs until maxOf(weekToMs, weekFromMs + 1) }
        for (offset in 0 until DAYS) {
            val day = weekStart.plusDays(offset.toLong())
            val fromMs = dayStartMs(day, z)
            val endMs = dayStartMs(day.plusDays(1), z)
            val toMs = minOf(endMs, now).coerceAtLeast(fromMs)
            // A day that ended more than the settle time ago does not change: read it once. Today
            // and a day that just ended are read again.
            val settled = now >= endMs + StoreTimelineReader.SETTLE_MS
            val read = if (settled) {
                cache.days[day] ?: readDay(day, z, now, sims).also { cache.days[day] = it }
            } else {
                readDay(day, z, now, sims)
            }
            for (key in read.keys) if (keys.size < MAX_NEW_TOWER_CHECKS) keys += key
            blindMs = saturatingAdd(blindMs, read.blindMs)
            read.segments.forEach { time[it.netType] = saturatingAdd(time[it.netType] ?: 0L, it.span.durationMs) }
            val marks = weekIncidents
                .filter { it.startEpochMs in fromMs until maxOf(toMs, fromMs + 1) }
                .map { EventMark(it.startEpochMs.coerceAtLeast(0L), it.verdict) }
                .sortedBy { it.atMs }
            days += WeekDay(day = day, segments = read.segments, marks = marks)
        }
        var newTowers = 0
        for (key in keys) {
            // The first sighting of a cell never changes once it is known, so it is asked once.
            val first = if (key in cache.firstSeen) {
                cache.firstSeen[key]
            } else {
                cells.get(key, SIGHTING_LIMIT).minOfOrNull { it.tsMs }.also {
                    if (cache.firstSeen.size >= MAX_CACHED_CELLS) cache.firstSeen.clear()
                    if (it != null) cache.firstSeen[key] = it
                }
            } ?: continue
            if (first >= weekFromMs) newTowers++
        }
        return WeekSummary(
            weekStart = weekStart,
            days = days,
            counts = countsOf(weekIncidents, newTowers),
            previousCounts = null,
            timeOnNetwork = time.map { (type, ms) -> NetTypeTime(type, ms) },
            events = weekIncidents.map(::incidentEvent).sortedBy { it.atMs }.take(ReadLimits.MAX_ITEMS),
            blindMs = blindMs,
        )
    }

    companion object {
        const val MAX_NEW_TOWER_CHECKS: Int = 200
        private const val MAX_CACHED_CELLS: Int = 2_000
        private const val DAYS = 7L
        private const val SIGHTING_LIMIT: Int = 100

        /** The week counts of [incidents]. Pure, for tests. */
        internal fun countsOf(incidents: List<Incident>, newTowers: Int): WeekCounts = WeekCounts(
            attacksBlocked = incidents.count { it.verdict == Verdict.LIKELY_ATTACK && it.actionsTaken.isNotEmpty() },
            worthALook = incidents.count { it.verdict == Verdict.WORTH_A_LOOK },
            newTowers = newTowers.coerceAtLeast(0),
        )

        private fun saturatingAdd(a: Long, b: Long): Long = if (b > 0 && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }
}
