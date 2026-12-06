package dev.nightjar.mast.app.wiring.readers

import dev.nightjar.mast.app.wiring.correlation.regionDisplayName
import dev.nightjar.mast.app.wiring.readmodels.LiveRadioState
import dev.nightjar.mast.app.wiring.readmodels.RadioFold
import dev.nightjar.mast.app.wiring.readmodels.readsOnChange
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.DayMark
import dev.nightjar.mast.core.api.read.NetSegment
import dev.nightjar.mast.core.api.read.SimTrack
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineEvent
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.core.api.read.TimelineReader
import dev.nightjar.mast.core.api.read.TowerVisit
import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.core.api.store.ArrivalStore
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.radio.TableChanges
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flow
import nightjar.contract.v1.NetType
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** The SIM slots that the history readers look at: the ones seen live, plus the first two slots. */
internal fun historySims(radio: LiveRadioState): List<SimSlot> =
    (radio.read { it.slots } + listOf(SimSlot(0), SimSlot(1))).distinct().sortedBy { it.index }

/** The start of [day] in [zone], in epoch milliseconds, never below 0. */
internal fun dayStartMs(day: LocalDate, zone: ZoneId): Long =
    day.atStartOfDay(zone).toInstant().toEpochMilli().coerceAtLeast(0L)

/** The local day of [epochMs] in [zone]. */
internal fun localDay(epochMs: Long, zone: ZoneId): LocalDate =
    Instant.ofEpochMilli(epochMs.coerceAtLeast(0L)).atZone(zone).toLocalDate()

/**
 * The spans in `[fromMs, toMs)` in which NightJar could not see the modem (the stored monitoring
 * gaps). A quiet radio is not a blind span: the phone writes a sample only when the cell or the
 * signal changes, so only a recorded gap is blind.
 */
typealias BlindSpans = suspend (fromMs: Long, toMs: Long) -> List<TimeSpan>

/** No blind spans. */
val NO_BLIND_SPANS: BlindSpans = { _, _ -> emptyList() }

/**
 * What the modem said about encryption for one SIM in a range.
 *
 * @property notEncrypted the spans with the cipher off, in time order, with no overlap.
 * @property seen true when the modem gave the cipher state (on or off) for some time of the range.
 */
data class CipherRead(val notEncrypted: List<TimeSpan>, val seen: Boolean) {
    companion object {
        /** Nothing known. */
        val NONE = CipherRead(emptyList(), seen = false)
    }
}

/** The cipher state of [sim] in `[fromMs, toMs)`, from the stored network type spans. */
typealias CipherSpans = suspend (sim: SimSlot, fromMs: Long, toMs: Long) -> CipherRead

/** No cipher state. */
val NO_CIPHER_SPANS: CipherSpans = { _, _, _ -> CipherRead.NONE }

/** The stored value of a span with the cipher on. */
internal const val CIPHER_ON = "on"

/** The stored value of a span with the cipher off. */
internal const val CIPHER_OFF = "off"

/**
 * The cipher state of stored spans inside `[fromMs, toMs)`. A span that is still open lasts to
 * [toMs]. "unknown" or no value is not seen. Pure, for tests.
 *
 * @param spans the `(start, end or null, cipher)` of each stored span.
 */
internal fun cipherOf(spans: List<Triple<Long, Long?, String?>>, fromMs: Long, toMs: Long): CipherRead {
    var seen = false
    val off = ArrayList<TimeSpan>()
    for ((start, end, cipher) in spans) {
        if (cipher != CIPHER_ON && cipher != CIPHER_OFF) continue
        val stop = end ?: toMs
        if (stop <= start) continue
        val inside = clip(TimeSpan(start, stop), fromMs, toMs) ?: continue
        seen = true
        if (cipher == CIPHER_OFF) off += inside
    }
    return CipherRead(mergeSpans(off), seen)
}

/** How far before a range [carriedIn] looks for the sample that holds into the range. */
private const val CARRY_IN_LOOK_BACK_MS: Long = 24L * 60 * 60_000L

/**
 * The newest sample of [sim] before [fromMs], within a day, or null. A sample is a step that holds
 * until the next one, so this sample is the state at the start of the range. The store reads one
 * row, not the samples of the look-back.
 */
internal suspend fun SampleStore.carriedIn(sim: SimSlot, fromMs: Long): CellSample? =
    lastSampleBefore(sim, fromMs, CARRY_IN_LOOK_BACK_MS)

/** The part of [span] inside `[fromMs, toMs)`, or null when nothing is left. */
internal fun clip(span: TimeSpan, fromMs: Long, toMs: Long): TimeSpan? {
    val start = maxOf(span.startMs, fromMs)
    val end = minOf(span.endMs, toMs)
    return if (end > start) TimeSpan(start, end) else null
}

/**
 * The union of [spans], sorted by start, with overlapping or touching spans joined. Stored
 * monitoring gaps overlap by design (one row per SIM, device-wide rows, open gaps stretched to the
 * end of the range), but a [TimelineDay] needs ordered, disjoint blind spans.
 */
internal fun mergeSpans(spans: List<TimeSpan>): List<TimeSpan> {
    if (spans.size < 2) return spans
    val merged = ArrayList<TimeSpan>(spans.size)
    var start = Long.MIN_VALUE
    var end = Long.MIN_VALUE
    var open = false
    for (span in spans.sortedWith(compareBy({ it.startMs }, { it.endMs }))) {
        if (open && span.startMs <= end) {
            if (span.endMs > end) end = span.endMs
        } else {
            if (open) merged += TimeSpan(start, end)
            start = span.startMs
            end = span.endMs
            open = true
        }
    }
    if (open) merged += TimeSpan(start, end)
    return merged
}

/** One SIM track with its change events. */
internal data class BuiltTrack(val track: SimTrack, val events: List<TimelineEvent>)

/**
 * Builds the track of [sim] from samples in time order. Each sample lasts until the next one, and
 * the newest lasts until [endMs]. A change of network type or tower between two samples is an
 * event. Pure, for tests.
 */
internal fun buildTrack(sim: SimSlot, list: List<CellSample>, endMs: Long): BuiltTrack {
    val builder = TrackBuilder(sim)
    for (sample in list) builder.add(sample)
    return builder.build(endMs)
}

/**
 * Builds a [BuiltTrack] one sample at a time, so a day is read once and then only extended. The
 * builder keeps runs, not samples: a run of the same network type or tower is one segment or visit,
 * so a day of 1 Hz samples is a few hundred entries however many rows it came from.
 *
 * A sample lasts until the next one, so the newest sample waits in [pending] until the next sample
 * or [build] says where it ends. [build] works on a copy and leaves the builder as it was, so the
 * same builder serves every later read.
 */
internal class TrackBuilder private constructor(
    private val sim: SimSlot,
    private val segments: ArrayList<NetSegment>,
    private val visits: ArrayList<TowerVisit>,
    private val events: ArrayList<TimelineEvent>,
    private var lastType: NetType?,
    private var lastKey: String?,
    private var pending: CellSample?,
    private var count: Int,
) {
    constructor(sim: SimSlot) : this(sim, ArrayList(), ArrayList(), ArrayList(), null, null, null, 0)

    /** The number of samples added. */
    val samples: Int get() = count

    /** Adds the next sample, in time order. */
    fun add(sample: CellSample) {
        pending?.let { process(it, sample.tsMs) }
        pending = sample
        count++
    }

    /** The track with the newest sample lasting until [endMs], and [tail] added after the samples so far. */
    fun build(endMs: Long, tail: List<CellSample> = emptyList()): BuiltTrack {
        val copy = TrackBuilder(
            sim, ArrayList(segments), ArrayList(visits), ArrayList(events), lastType, lastKey, pending, count,
        )
        for (sample in tail) copy.add(sample)
        copy.pending?.let { copy.process(it, endMs) }
        return BuiltTrack(SimTrack(sim = sim, segments = copy.segments, towers = copy.visits), copy.events)
    }

    private fun process(sample: CellSample, stop: Long) {
        if (stop <= sample.tsMs) return
        val type = sample.netType.takeIf { RadioFold.known(it) }
        if (type != null) {
            val last = segments.lastOrNull()
            if (last != null && last.netType == type && last.span.endMs == sample.tsMs) {
                segments[segments.lastIndex] = last.copy(span = TimeSpan(last.span.startMs, stop))
            } else {
                segments += NetSegment(TimeSpan(sample.tsMs, stop), type)
            }
            if (lastType != null && lastType != type) {
                events += TimelineEvent(
                    atMs = sample.tsMs,
                    kind = TimelineEventKind.NETWORK_CHANGE,
                    sim = sim,
                    fromNetType = lastType,
                    toNetType = type,
                )
            }
            lastType = type
        }
        val ref = sample.cellKey?.let { RadioFold.towerRef(it, type) }
        if (ref != null) {
            val last = visits.lastOrNull()
            if (last != null && last.tower.cellKey == ref.cellKey && last.span.endMs == sample.tsMs) {
                visits[visits.lastIndex] = last.copy(span = TimeSpan(last.span.startMs, stop))
            } else {
                visits += TowerVisit(ref, TimeSpan(sample.tsMs, stop))
            }
            if (lastKey != null && lastKey != ref.cellKey) {
                events += TimelineEvent(atMs = sample.tsMs, kind = TimelineEventKind.TOWER_CHANGE, sim = sim, tower = ref)
            }
            lastKey = ref.cellKey
        }
    }
}

/** The timeline event of an incident. A single SIM keeps its slot; more SIMs give the device. */
internal fun incidentEvent(incident: Incident): TimelineEvent = TimelineEvent(
    atMs = incident.startEpochMs.coerceAtLeast(0L),
    kind = TimelineEventKind.INCIDENT,
    sim = incident.sims.singleOrNull()?.takeIf { !it.isDevice } ?: SimSlot.DEVICE,
    incidentId = incident.id,
    incidentType = incident.type,
    verdict = incident.verdict,
    protectedByAction = incident.actionsTaken.isNotEmpty(),
)

/**
 * The timeline event of an arrival. It holds the country code and the place, never a position.
 * A stored region code (two capital letters) is shown as the country name in [locale], read now, so
 * a change of language also changes old rows. A region that the system cannot name gives no place,
 * and the row shows the country code. Any other stored text is a place name and stays as it is.
 */
internal fun arrivalEvent(record: ArrivalRecord, locale: Locale = Locale.getDefault()): TimelineEvent {
    val stored = record.placeName?.trim()?.takeIf { it.isNotEmpty() }
    val isRegion = stored != null && stored.length == 2 && stored.all { it in 'A'..'Z' }
    return TimelineEvent(
        atMs = record.atMs.coerceAtLeast(0L),
        kind = TimelineEventKind.ARRIVAL,
        sim = record.sim,
        arrivalMcc = record.mcc,
        arrivalPlace = if (isRegion) regionDisplayName(stored!!, locale) else stored,
    )
}

/**
 * [TimelineReader] on the stored serving cell samples and incidents.
 *
 * - A track per SIM with samples that day (see [buildTrack]). A sample holds until the next one, and
 *   the sample before the day holds at its start. The blind spans are the stored monitoring gaps of
 *   the day, so a quiet radio never reads as blind.
 * - Events: the tower and network type changes, each arrival and each incident that started that
 *   day, in time order, at most [MAX_EVENTS]. A change to a cell that the store saw for the first time
 *   that day is a new cell ([TowerState.NEW]), which the list shows as a row.
 * - A day is read when it is collected, when a table that it reads changes (the store tells the
 *   app), and at each [refreshOn] event (the open end of today moves with the clock). No timer
 *   runs.
 * - Day marks: a day is monitored when it has stored samples; its verdict is the strongest incident
 *   that started that day. A day without samples has no verdict, never "clear".
 */
class StoreTimelineReader(
    private val samples: SampleStore,
    private val incidents: IncidentStore,
    private val arrivals: ArrivalStore,
    private val radio: LiveRadioState,
    private val zone: () -> ZoneId,
    private val clock: () -> Long,
    private val changes: TableChanges,
    private val refreshOn: Flow<Unit>,
    private val blindSpans: BlindSpans = NO_BLIND_SPANS,
    private val readContext: CoroutineContext = EmptyCoroutineContext,
    private val cipherSpans: CipherSpans = NO_CIPHER_SPANS,
    private val installedMs: () -> Long? = { null },
    private val firstSeenMs: suspend (cellKey: String) -> Long? = { null },
    private val modemRestarts: suspend (fromMs: Long, toMs: Long) -> List<Long> = { _, _ -> emptyList() },
    private val serviceLosses: ServiceLossTimes = { _, _, _ -> emptyList() },
) : TimelineReader {

    override fun installedDay(): Flow<LocalDate?> =
        flow { emit(installedMs()?.let { localDay(it, zone()) }) }.flowOn(readContext)

    override fun day(day: LocalDate): Flow<TimelineDay> {
        // One cache per collector: it holds the part of the day that is settled, so a refresh reads
        // only the rows since the last one and never the whole day again.
        val cache = DayCache(day)
        // A failed read emits nothing that round, so a failure never reads as "nothing there". A failed
        // first read emits a day marked as not read, so the screen does not wait for ever on one day.
        // A day before yesterday is settled: a sample write cannot change it, so it does not wake the
        // read. The 7 day reads of a week then do not all read again for each sample of today.
        val settled = day.isBefore(localDay(clock(), zone()).minusDays(1))
        return changes.readsOnChange(
            if (settled) ReadTables.TIMELINE_SETTLED_DAY else ReadTables.TIMELINE,
            refreshOn,
            readContext,
            onFirstFailure = { TimelineDay(day = day, tracks = emptyList(), events = emptyList(), readFailed = true) },
        ) { cache.read() }
    }

    override fun marks(from: LocalDate, to: LocalDate): Flow<List<DayMark>> {
        val cache = MarksCache(from, to)
        return changes.readsOnChange(ReadTables.TIMELINE, refreshOn, readContext) { cache.read() }
    }

    /** The cipher state of one SIM. A failed read knows nothing, so the day never claims "encrypted". */
    private suspend fun cipherRead(sim: SimSlot, fromMs: Long, toMs: Long): CipherRead = try {
        if (toMs > fromMs) cipherSpans(sim, fromMs, toMs) else CipherRead.NONE
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        CipherRead.NONE
    }

    private fun SimTrack.withCipher(read: CipherRead): SimTrack =
        copy(notEncrypted = read.notEncrypted, encryptionSeen = read.seen || read.notEncrypted.isNotEmpty())

    /** The settled samples of one SIM on the day: the builder holds them, [cursor] is where the next read starts. */
    private class SimDay(val builder: TrackBuilder, var cursor: Long)

    /** [event] with the state NEW when it is a change to a cell that was first seen between [fromMs] and [endMs]. */
    private suspend fun withNewCell(event: TimelineEvent, fromMs: Long, endMs: Long): TimelineEvent {
        val tower = event.tower ?: return event
        if (event.kind != TimelineEventKind.TOWER_CHANGE) return event
        val first = try {
            firstSeenMs(tower.cellKey)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            null
        }
        return if (first != null && first >= fromMs && first < endMs) event.copy(tower = tower.copy(state = TowerState.NEW)) else event
    }

    /**
     * The read of one day, kept between refreshes.
     *
     * - Rows older than [SETTLE_MS] are settled: the store writer commits in batches, so a newer row
     *   can still be on its way. Settled rows are read once, in windows of [CHUNK_MS], and folded into
     *   a [TrackBuilder] that keeps runs, not samples.
     * - The rows of the last [SETTLE_MS] are read again each refresh and only added to a copy.
     * - A past day settles at its end and is not read again.
     * - Everything is read again when the time zone changes, the clock moves back, or after
     *   [REBUILD_MS], so a row that arrived later than [SETTLE_MS] still shows.
     */
    private inner class DayCache(private val day: LocalDate) {
        private var zoneId: ZoneId? = null
        private var builtAtMs = 0L
        private val sims = HashMap<SimSlot, SimDay>()

        suspend fun read(): TimelineDay {
            val z = zone()
            val now = clock()
            if (z != zoneId || now < builtAtMs || now - builtAtMs >= REBUILD_MS) {
                sims.clear()
                zoneId = z
                builtAtMs = now
            }
            val fromMs = dayStartMs(day, z)
            val endMs = dayStartMs(day.plusDays(1), z)
            val toMs = minOf(endMs, now).coerceAtLeast(fromMs)
            val settledMs = if (now >= endMs + SETTLE_MS) endMs else (now - SETTLE_MS).coerceIn(fromMs, endMs)
            val tracks = ArrayList<SimTrack>()
            val events = ArrayList<TimelineEvent>()
            val blind = ArrayList<TimeSpan>()
            for (sim in historySims(radio)) {
                var state = sims[sim]
                if (state == null) {
                    state = SimDay(TrackBuilder(sim), fromMs)
                    // The sample before the day still holds at its start.
                    samples.carriedIn(sim, fromMs)?.let { state.builder.add(it.copy(tsMs = fromMs)) }
                    sims[sim] = state
                }
                while (state.cursor < settledMs) {
                    val windowEnd = minOf(state.cursor + CHUNK_MS, settledMs)
                    val rows = samples.changeSamples(sim, state.cursor, windowEnd - 1)
                        .filter { it.tsMs in state.cursor until windowEnd }
                        .sortedBy { it.tsMs }
                    for (row in rows) state.builder.add(row)
                    state.cursor = windowEnd
                }
                val tail = if (toMs > settledMs) {
                    samples.changeSamples(sim, settledMs, toMs - 1).filter { it.tsMs in settledMs until toMs }.sortedBy { it.tsMs }
                } else {
                    emptyList()
                }
                if (state.builder.samples == 0 && tail.isEmpty()) continue
                val built = state.builder.build(toMs, tail)
                tracks += built.track.withCipher(cipherRead(sim, fromMs, toMs))
                events += built.events.map { withNewCell(it, fromMs, endMs) }
            }
            // A SIM with no samples can still lose service, so every SIM of the day is read. A failed
            // read leaves the day without these rows; the rest of the day still shows.
            for (sim in tracks.map { it.sim }.distinct()) {
                val lost = try {
                    serviceLosses(sim, fromMs, endMs)
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    emptyList()
                }
                events += lost.filter { it in fromMs until endMs }
                    .map { TimelineEvent(atMs = it, kind = TimelineEventKind.SERVICE_LOST, sim = sim) }
            }
            if (tracks.isNotEmpty()) blind += mergeSpans(blindSpans(fromMs, toMs).mapNotNull { clip(it, fromMs, toMs) })
            events += incidents.listSummaries(fromMs, toMs, MAX_EVENTS).filter { it.startEpochMs in fromMs until toMs }.map(::incidentEvent)
            // A failed read leaves the day without its arrivals; the rest of the day still shows.
            val arrived = try {
                arrivals.between(fromMs, endMs)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                emptyList()
            }
            events += arrived.map(::arrivalEvent)
            // The same: a failed read leaves the day without its modem restarts.
            val restarted = try {
                modemRestarts(fromMs, endMs)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                emptyList()
            }
            events += restarted.filter { it in fromMs until endMs }
                .map { TimelineEvent(atMs = it, kind = TimelineEventKind.MODEM_RESTART, sim = SimSlot.DEVICE) }
            return TimelineDay(day = day, tracks = tracks, events = events.sortedBy { it.atMs }.take(MAX_EVENTS), blindSpans = blind)
        }
    }

    /**
     * The day marks of a range, kept between refreshes.
     *
     * A day is monitored when it has a stored sample or a stored minute rollup. The raw samples
     * go after a week, the rollups stay longer, so an older day still shows as monitored. The
     * store answers with the starts of the quarter hours that hold data and reads no sample rows.
     * A day before today does not change, so it is asked once; only today is asked again. The
     * range is asked again in full every [REBUILD_MS] and when the zone or the clock changes.
     */
    private inner class MarksCache(private val from: LocalDate, private val to: LocalDate) {
        private var zoneId: ZoneId? = null
        private var builtAtMs = 0L
        private var settledThrough: LocalDate? = null
        private val settled = HashSet<LocalDate>()

        suspend fun read(): List<DayMark> {
            if (to.isBefore(from)) return emptyList()
            val z = zone()
            val now = clock()
            if (z != zoneId || now < builtAtMs || now - builtAtMs >= REBUILD_MS) {
                settled.clear()
                settledThrough = null
                zoneId = z
                builtAtMs = now
            }
            val days = generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.take(MAX_DAYS).toList()
            val last = days.last()
            val scanFrom = settledThrough?.plusDays(1)?.let { if (it.isAfter(from)) it else from } ?: from
            val scanned = HashSet<LocalDate>()
            if (!scanFrom.isAfter(last)) {
                val fromMs = dayStartMs(scanFrom, z)
                val toMs = dayStartMs(last.plusDays(1), z)
                for (sim in historySims(radio)) {
                    for (start in samples.activeBuckets(sim, fromMs, toMs, QUARTER_MS)) scanned += localDay(start, z)
                }
            }
            val today = localDay(now, z)
            val through = minOf(last, today.minusDays(1))
            if (!through.isBefore(scanFrom)) {
                scanned.filterTo(settled) { !it.isAfter(through) }
                settledThrough = through
            }
            val monitored = settled + scanned
            val verdicts = incidents.listSummaries(dayStartMs(from, z), dayStartMs(last.plusDays(1), z), MAX_EVENTS)
                .groupBy { localDay(it.startEpochMs, z) }
                .mapValues { (_, list) -> list.maxByOrNull { it.verdict.code }?.verdict }
            return days.map { d ->
                val seen = d in monitored
                DayMark(day = d, verdict = if (seen) verdicts[d] else null, monitored = seen)
            }
        }
    }

    companion object {
        const val MAX_EVENTS: Int = 500
        const val MAX_DAYS: Int = 366
        private const val HOUR_MS: Long = 3_600_000L

        /** The bucket of a day mark: a quarter hour lines up with every real time zone offset. */
        private const val QUARTER_MS: Long = 15 * 60_000L

        /** Rows newer than this may still wait in the store writer, so they are not settled yet. */
        const val SETTLE_MS: Long = 30_000L

        /** The window of one read of settled rows. */
        const val CHUNK_MS: Long = HOUR_MS

        /** After this long the whole day is read again. */
        const val REBUILD_MS: Long = 15 * 60_000L
    }
}
