package dev.nightjar.mast.app.wiring.recorder2

import dev.nightjar.mast.recorder.events.RecordedEvent
import dev.nightjar.mast.recorder.replay.source.EventPosition
import dev.nightjar.mast.recorder.replay.source.RecordedBoot
import dev.nightjar.mast.recorder.replay.source.RecordedEventReader
import dev.nightjar.mast.recorder.replay.source.RecordedGap
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.MonitoringGapRow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.ByteString.Companion.toByteString
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The store reads that [StoreRecordedEventReader] needs. The app binds it to the event and modem
 * health DAOs. A failed read throws.
 */
internal interface EventRowSource {
    /** Events with a wall time from [fromMs] (inclusive) to [toMs] (exclusive), by time then id. */
    suspend fun between(fromMs: Long, toMs: Long, limit: Int): List<EventRow>

    /** The events with these ids. Unknown ids are skipped. */
    suspend fun byIds(ids: Collection<Long>): List<EventRow>

    /** The slot that the SIM row [simId] holds now, or null when the SIM is unknown or removed. */
    suspend fun slotOf(simId: Long): Int?

    /** The monitoring gaps that overlap the range. */
    suspend fun gaps(fromMs: Long, toMs: Long): List<MonitoringGapRow>
}

/** [EventRowSource] over the store DAOs. */
internal class DaoEventRowSource(
    private val events: EventDao,
    private val health: ModemHealthDao,
) : EventRowSource {
    override suspend fun between(fromMs: Long, toMs: Long, limit: Int): List<EventRow> =
        events.eventsBetween(fromMs = fromMs, toMs = toMs, simId = null, types = null, limit = limit)

    override suspend fun byIds(ids: Collection<Long>): List<EventRow> = events.eventsByIds(ids)

    override suspend fun slotOf(simId: Long): Int? = events.slotForSimId(simId)?.index?.takeIf { it >= 0 }

    override suspend fun gaps(fromMs: Long, toMs: Long): List<MonitoringGapRow> = health.gaps(fromMs, toMs)
}

/**
 * The recorded events and monitoring gaps of the store, for the replay of recorded events.
 *
 * - The store keeps a SIM row id for each event, and no slot history. An event row gets the slot
 *   that its SIM holds now. An event with no SIM row id is device-wide (slot -1). An event of a SIM
 *   that has no slot now (it was removed) is left out, because no slot is known to be its slot. It
 *   is counted in [unplacedRows].
 * - A gap of a SIM that has no slot now is given with no SIM, so it shows for every SIM. A gap
 *   says that monitoring was missing, so showing it more widely never hides a gap.
 * - The store lists events by wall time, and a page of [events] must be ordered by
 *   [EventPosition]. A wall clock step makes the two orders differ. So [boots] reads the range
 *   once, in chunks of at most [chunkSize] rows, and keeps a small index (position and row id of
 *   each matching event) per boot. Each page then reads only its own rows by id. A query with a
 *   new range builds a new index. The index is a snapshot: events written after it was built are
 *   not in the replay.
 * - A range with more than [indexCap] matching events gets no index. Each page then reads the
 *   whole range again and keeps the first rows after the cursor. That is slower but gives the same
 *   pages with a bounded memory.
 * - A row that retention removed after the index was built is skipped, and the page is filled up
 *   from the next rows, so a short page still means the end of the boot.
 * - Many events with the same wall time millisecond: the chunk grows, up to [MAX_CHUNK_SIZE] rows.
 *   More than that in one millisecond cannot be read past: the scan stops there and counts it in
 *   [truncatedScans].
 */
@Singleton
class StoreRecordedEventReader internal constructor(
    private val rows: EventRowSource,
    private val chunkSize: Int,
    private val indexCap: Int,
) : RecordedEventReader {

    @Inject
    constructor(events: EventDao, health: ModemHealthDao) :
        this(DaoEventRowSource(events, health), DEFAULT_CHUNK_SIZE, DEFAULT_INDEX_CAP)

    init {
        require(chunkSize in 1..MAX_CHUNK_SIZE) { "The chunk size must be 1 to $MAX_CHUNK_SIZE rows." }
        require(indexCap >= 0) { "The index cap must not be negative." }
    }

    private val lock = Mutex()
    private var index: QueryIndex? = null
    private val unplaced = AtomicLong(0L)
    private val truncated = AtomicLong(0L)

    /** How often a read event row was left out because its SIM has no slot now. */
    val unplacedRows: Long get() = unplaced.get()

    /** How many range scans stopped early at a millisecond with too many events. */
    val truncatedScans: Long get() = truncated.get()

    private data class Query(val fromMs: Long, val toMs: Long, val sims: Set<Int>)

    private class Entry(val position: EventPosition, val id: Long)

    private class QueryIndex(
        val query: Query,
        val boots: List<RecordedBoot>,
        // Null when the range had more matching events than the cap.
        val entries: Map<String, List<Entry>>?,
        val slots: MutableMap<Long, Int?>,
    )

    override suspend fun boots(fromMs: Long, toMs: Long, sims: Set<Int>): List<RecordedBoot> {
        val query = Query(fromMs, toMs, sims)
        if (fromMs >= toMs) return emptyList()
        return lock.withLock {
            // A new replay starts with its boots: always read the range again.
            build(query).also { index = it }.boots
        }
    }

    override suspend fun events(
        bootId: String,
        fromMs: Long,
        toMs: Long,
        sims: Set<Int>,
        after: EventPosition?,
        limit: Int,
    ): List<RecordedEvent> {
        if (fromMs >= toMs || limit <= 0) return emptyList()
        val query = Query(fromMs, toMs, sims)
        return lock.withLock {
            val current = index?.takeIf { it.query == query } ?: build(query).also { index = it }
            val entries = current.entries
            if (entries == null) {
                scanPage(query, bootId, after, limit, current.slots)
            } else {
                indexedPage(query, bootId, entries[bootId].orEmpty(), after, limit, current.slots)
            }
        }
    }

    override suspend fun gaps(fromMs: Long, toMs: Long): List<RecordedGap> {
        if (fromMs >= toMs) return emptyList()
        val slots = HashMap<Long, Int?>()
        return rows.gaps(fromMs, toMs).map { row ->
            RecordedGap(
                startMs = row.startMs,
                endMs = row.endMs,
                cause = row.cause,
                // A removed SIM has no slot: the gap shows for every SIM.
                sim = row.simId?.let { id -> slotOf(id, slots) },
            )
        }
    }

    // Index.

    private suspend fun build(query: Query): QueryIndex {
        val slots = HashMap<Long, Int?>()
        val firstMs = LinkedHashMap<String, Long>()
        var entries: HashMap<String, MutableList<Entry>>? = HashMap()
        var count = 0
        scan(query.fromMs, query.toMs) { row ->
            val sim = simOf(row, slots) ?: return@scan
            if (!matches(sim, query.sims)) return@scan
            val first = firstMs[row.bootId]
            if (first == null || row.tsMs < first) firstMs[row.bootId] = row.tsMs
            val built = entries ?: return@scan
            if (count >= indexCap) {
                // Too many events for an index: the pages scan the range instead.
                entries = null
                return@scan
            }
            built.getOrPut(row.bootId) { ArrayList() }.add(Entry(positionOf(row), row.id))
            count++
        }
        val sorted = entries?.mapValues { (_, list) -> list.sortedBy { it.position } }
        val boots = firstMs.map { (bootId, ms) -> RecordedBoot(bootId, ms) }
            .sortedWith(compareBy<RecordedBoot> { it.firstMs }.thenBy { it.bootId })
        return QueryIndex(query, boots, sorted, slots)
    }

    private suspend fun indexedPage(
        query: Query,
        bootId: String,
        list: List<Entry>,
        after: EventPosition?,
        limit: Int,
        slots: MutableMap<Long, Int?>,
    ): List<RecordedEvent> {
        val out = ArrayList<RecordedEvent>()
        var next = if (after == null) 0 else firstAfter(list, after)
        while (out.size < limit && next < list.size) {
            val end = minOf(list.size, next + (limit - out.size))
            val wanted = list.subList(next, end)
            val found = rows.byIds(wanted.map { it.id }).associateBy { it.id }
            for (entry in wanted) {
                // Retention may have removed the row since the index was built.
                val row = found[entry.id] ?: continue
                if (row.bootId != bootId || !inRange(row, query)) continue
                val sim = simOf(row, slots) ?: continue
                if (!matches(sim, query.sims)) continue
                out.add(toEvent(row, sim))
            }
            next = end
        }
        return out.sortedBy { EventPosition.of(it) }
    }

    private suspend fun scanPage(
        query: Query,
        bootId: String,
        after: EventPosition?,
        limit: Int,
        slots: MutableMap<Long, Int?>,
    ): List<RecordedEvent> {
        // The largest kept position on top, so a smaller one replaces it.
        val kept = PriorityQueue<Pair<EventPosition, RecordedEvent>>(compareByDescending { it.first })
        scan(query.fromMs, query.toMs) { row ->
            if (row.bootId != bootId) return@scan
            val position = positionOf(row)
            if (after != null && position <= after) return@scan
            val top = kept.peek()
            if (kept.size >= limit && top != null && position >= top.first) return@scan
            val sim = simOf(row, slots) ?: return@scan
            if (!matches(sim, query.sims)) return@scan
            kept.add(position to toEvent(row, sim))
            if (kept.size > limit) kept.poll()
        }
        return kept.sortedBy { it.first }.map { it.second }
    }

    // Scan.

    /**
     * Visits every event row of the range once, in store order (wall time, then id). Reads chunks
     * of [chunkSize] rows. The next chunk starts at the wall time of the last row and skips the
     * rows of that millisecond that were visited.
     */
    private suspend fun scan(fromMs: Long, toMs: Long, visit: suspend (EventRow) -> Unit) {
        var cursorMs = fromMs
        var lastId: Long? = null
        var limit = chunkSize
        while (true) {
            val chunk = rows.between(cursorMs, toMs, limit)
            var moved = false
            var lastMs = cursorMs
            var lastRowId = lastId
            for (row in chunk) {
                if (row.tsMs < cursorMs || row.tsMs >= toMs) continue
                if (row.tsMs == cursorMs && lastId != null && row.id <= lastId) continue
                visit(row)
                moved = true
                lastMs = row.tsMs
                lastRowId = row.id
            }
            // A short chunk is the last one.
            if (chunk.size < limit) return
            if (moved) {
                // The same millisecond again: keep the larger chunk, it holds the visited rows too.
                if (lastMs != cursorMs) limit = chunkSize
                cursorMs = lastMs
                lastId = lastRowId
            } else {
                if (limit >= MAX_CHUNK_SIZE) {
                    truncated.incrementAndGet()
                    return
                }
                // Every row of the chunk was visited before: read a larger chunk.
                limit = if (limit > MAX_CHUNK_SIZE / 2) MAX_CHUNK_SIZE else limit * 2
            }
        }
    }

    // Rows.

    /** The slot of [row], -1 for a device-wide row, or null when its SIM has no slot now. */
    private suspend fun simOf(row: EventRow, slots: MutableMap<Long, Int?>): Int? {
        val id = row.simId ?: return DEVICE_SLOT
        val slot = slotOf(id, slots)
        if (slot == null) unplaced.incrementAndGet()
        return slot
    }

    private suspend fun slotOf(simId: Long, slots: MutableMap<Long, Int?>): Int? {
        if (slots.containsKey(simId)) return slots[simId]
        val slot = rows.slotOf(simId)?.takeIf { it >= 0 }
        slots[simId] = slot
        return slot
    }

    internal companion object {
        /** The rows read in one store call. */
        const val DEFAULT_CHUNK_SIZE: Int = 2_000

        /** The largest chunk, for many events in one wall time millisecond. */
        const val MAX_CHUNK_SIZE: Int = 65_536

        /** The most events of one range that get an index. */
        const val DEFAULT_INDEX_CAP: Int = 200_000

        private const val DEVICE_SLOT: Int = -1

        fun positionOf(row: EventRow): EventPosition = EventPosition(row.tsElapsedNs, row.seq, row.source)

        /** A device-wide row always matches. No SIMs means all SIMs. */
        fun matches(sim: Int, sims: Set<Int>): Boolean = sim < 0 || sims.isEmpty() || sim in sims

        private fun inRange(row: EventRow, query: Query): Boolean = row.tsMs >= query.fromMs && row.tsMs < query.toMs

        /** The index of the first entry after [after] in the sorted [list], or its size. */
        private fun firstAfter(list: List<Entry>, after: EventPosition): Int {
            var low = 0
            var high = list.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (list[mid].position <= after) low = mid + 1 else high = mid
            }
            return low
        }

        fun toEvent(row: EventRow, sim: Int): RecordedEvent = RecordedEvent(
            bootId = row.bootId,
            source = row.source,
            seq = row.seq,
            tsElapsedNs = row.tsElapsedNs,
            tsMs = row.tsMs,
            sim = sim,
            confidence = row.confidence,
            backend = row.backend,
            type = row.type,
            schemaVersion = row.schemaVersion,
            payload = row.payload.toByteArray().toByteString(),
            rawRefs = row.rawRefs?.toByteArray()?.toByteString(),
            cellKey = row.cellKey,
        )
    }
}
