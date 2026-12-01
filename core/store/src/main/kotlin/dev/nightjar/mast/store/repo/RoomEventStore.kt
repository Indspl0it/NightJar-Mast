package dev.nightjar.mast.store.repo

import android.database.Cursor
import androidx.room.withTransaction
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.entity.RawEventRef
import dev.nightjar.mast.core.api.store.EventQuery
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.db.NightJarDatabase
import nightjar.contract.v1.NormalizedEvent
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The normalized events over the `events` table of the encrypted store, the table that the
 * recorder fills from the event bus.
 *
 * Sequence numbers: the store uses the `seq` column, the sequence number of the event. The table
 * keeps one row per boot, source and sequence number, so [appendBatch] of an event that the
 * recorder or an earlier append already wrote stores nothing new. A sequence number is unique only
 * per source and boot: [bySeqRange] and [maxSeq] cover every source, and rows with the same number
 * come back by row ID.
 *
 * Writes: [appendBatch] queues the rows on the store batching writer, which commits within its
 * flush interval (at most 1 second). A row that the writer refuses (a full queue) is inserted
 * directly, so an append never loses an event. The wall-clock time of an event without one is the
 * time of the append. The SIM slot maps to the `sims` row of the SIM in the slot at the event time;
 * an event of a slot with no row, or of the device, is stored without a SIM and comes back as
 * device-wide.
 *
 * Reads: a row comes back with the slot that its SIM holds now. A row that does not decode is left
 * out. [query] filters by time, sequence number, slot and event type, in ascending sequence order.
 *
 * Retention: [purgeBefore] keeps the events that a finding links as evidence and the pinned events.
 */
@Singleton
class RoomEventStore internal constructor(
    private val db: NightJarDatabase,
    private val writer: BatchingWriter,
    private val clock: StoreRepoClock,
    private val bootIdSource: () -> String,
) : EventStore {
    @Inject
    constructor(db: NightJarDatabase, writer: BatchingWriter, clock: StoreRepoClock) :
        this(db, writer, clock, { KernelBootId.read() })

    private val bootId: String by lazy { bootIdSource() }

    override suspend fun appendBatch(events: List<NormalizedEvent>) {
        if (events.isEmpty()) return
        val nowMs = clock.wallMs()
        val rows = events.map { event ->
            val atMs = if (event.ts_wall_ms > 0) event.ts_wall_ms else nowMs
            val simId = if (event.sim < 0) null else db.eventDao().simIdForSlot(SimSlot(event.sim), atMs)
            EventRowCodec.toRow(event, bootId, simId, nowMs)
        }
        val refused = rows.filterNot { writer.offer(QueuedRow.Event(it)) }
        if (refused.isNotEmpty()) db.withTransaction { db.eventDao().insertEvents(refused) }
    }

    override suspend fun bySeqRange(fromSeq: Long, toSeq: Long, limit: Int): List<NormalizedEvent> {
        requireLimit(limit)
        if (fromSeq > toSeq) return emptyList()
        return db.withTransaction { read(BY_SEQ_SQL, arrayOf(fromSeq, toSeq), limit) { true } }
    }

    override suspend fun query(query: EventQuery): List<NormalizedEvent> = db.withTransaction {
        read(QUERY_SQL, arrayOf(query.fromWallMs, query.toWallMs, query.afterSeq), query.limit) { event ->
            val simOk = query.sims.isEmpty() ||
                (event.sim >= SimSlot.DEVICE.index && SimSlot(event.sim) in query.sims)
            simOk && (query.types.isEmpty() || EventType.of(event) in query.types)
        }
    }

    override suspend fun maxSeq(): Long? = db.withTransaction {
        db.openHelper.writableDatabase.query(MAX_SEQ_SQL).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
        }
    }

    override suspend fun resolveRaw(ref: RawEventRef): ByteArray? =
        db.rawDao().framesByRefs(ref.bootId, listOf(ref.rawRef))
            .firstOrNull { it.rawRef == ref.rawRef && it.available }
            ?.bytes
            ?.toByteArray()

    override suspend fun purgeBefore(cutoffWallMs: Long): Int = db.withTransaction {
        db.openHelper.writableDatabase.compileStatement(PURGE_SQL).use { statement ->
            statement.bindLong(1, cutoffWallMs)
            statement.executeUpdateDelete()
        }
    }

    /**
     * The decoded events of [sql] with [args], in the query order, that pass [keep], at most
     * [limit]. The cursor is read only as far as needed.
     */
    private suspend fun read(
        sql: String,
        args: Array<Long>,
        limit: Int,
        keep: (NormalizedEvent) -> Boolean,
    ): List<NormalizedEvent> {
        val rows = ArrayList<EventRow>()
        val result = ArrayList<NormalizedEvent>()
        val slots = HashMap<Long, Int>()
        // Read in pages, so the SIM lookups (suspending DAO calls) run outside the open cursor.
        var offset = 0L
        while (result.size < limit) {
            rows.clear()
            val pageArgs = arrayOf<Any?>(*args, PAGE_ROWS, offset)
            db.openHelper.writableDatabase.query("$sql LIMIT ? OFFSET ?", pageArgs).use { cursor ->
                while (cursor.moveToNext()) rows += readRow(cursor)
            }
            if (rows.isEmpty()) break
            for (row in rows) {
                val sim = row.simId?.let { id -> slots[id] ?: slotIndexOf(id).also { slots[id] = it } }
                    ?: SimSlot.DEVICE.index
                val event = EventRowCodec.decode(row, sim) ?: continue
                if (keep(event)) {
                    result += event
                    if (result.size >= limit) break
                }
            }
            offset += rows.size
        }
        return result
    }

    /** The slot index that the SIM row [simId] holds now, or the device index when it holds none. */
    private suspend fun slotIndexOf(simId: Long): Int = db.eventDao().slotForSimId(simId)?.index ?: SimSlot.DEVICE.index

    private fun requireLimit(limit: Int) {
        require(limit in 1..EventQuery.MAX_LIMIT) { "The limit must be from 1 to ${EventQuery.MAX_LIMIT}: $limit" }
    }

    internal companion object {
        /** The rows read per page. */
        const val PAGE_ROWS: Long = 500L

        private const val COLUMNS: String = "id, boot_id, source, seq, ts_elapsed_ns, ts_ms, sim_id, confidence, " +
            "backend, type, schema_version, payload, raw_refs, qdb_ref, cell_key"

        const val BY_SEQ_SQL: String = "SELECT $COLUMNS FROM events WHERE seq >= ? AND seq <= ? ORDER BY seq, id"

        const val QUERY_SQL: String = "SELECT $COLUMNS FROM events " +
            "WHERE ts_ms >= ? AND ts_ms <= ? AND seq > ? ORDER BY seq, id"

        const val MAX_SEQ_SQL: String = "SELECT MAX(seq) FROM events"

        const val PURGE_SQL: String = "DELETE FROM events WHERE ts_ms < ? " +
            "AND NOT EXISTS (SELECT 1 FROM finding_evidence fe WHERE fe.event_id = events.id) " +
            "AND NOT EXISTS (SELECT 1 FROM pinned_events pe WHERE pe.event_id = events.id)"

        /** The row of the cursor in [COLUMNS] order. */
        fun readRow(cursor: Cursor): EventRow = EventRow(
            id = cursor.getLong(0),
            bootId = cursor.getString(1).orEmpty(),
            source = cursor.getInt(2),
            seq = cursor.getLong(3),
            tsElapsedNs = cursor.getLong(4),
            tsMs = cursor.getLong(5),
            simId = if (cursor.isNull(6)) null else cursor.getLong(6),
            confidence = cursor.getInt(7),
            backend = cursor.getString(8).orEmpty(),
            type = cursor.getInt(9),
            schemaVersion = cursor.getInt(10),
            payload = if (cursor.isNull(11)) Blob.EMPTY else Blob.of(cursor.getBlob(11)),
            rawRefs = if (cursor.isNull(12)) null else Blob.of(cursor.getBlob(12)),
            qdbRef = if (cursor.isNull(13)) null else cursor.getString(13),
            cellKey = if (cursor.isNull(14)) null else cursor.getString(14),
        )
    }
}
