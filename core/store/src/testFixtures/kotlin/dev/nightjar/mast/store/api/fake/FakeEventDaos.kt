package dev.nightjar.mast.store.api.fake

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.PinDao
import dev.nightjar.mast.store.api.PinRow
import dev.nightjar.mast.store.api.PinnedEventRow
import dev.nightjar.mast.store.api.RawDao
import dev.nightjar.mast.store.api.RawFrameRow
import dev.nightjar.mast.store.api.RawSliceRow
import dev.nightjar.mast.store.api.SchemaMetaRow
import dev.nightjar.mast.store.api.SimRow
import kotlinx.coroutines.flow.Flow

private val byTime = compareBy<EventRow>({ it.tsMs }, { it.id })

/** In-memory [EventDao]. */
class FakeEventDao(private val db: FakeDatabase = FakeDatabase()) : EventDao {
    override suspend fun upsertSim(sim: SimRow): Long = db.write {
        val existing = sims.values().firstOrNull { it.iccidHash == sim.iccidHash }
        if (existing != null) {
            sims.replace(sim.copy(id = existing.id))
            existing.id
        } else {
            // Like the real DAO: the store assigns the id, so a caller id from another SIM never conflicts.
            sims.insert(sim.copy(id = 0))
        }
    }

    override suspend fun simIdForSlot(slot: SimSlot, atMs: Long): Long? = db.read {
        if (slot.isDevice) {
            null
        } else {
            sims.values()
                .filter { it.slot == slot.index && it.firstSeenMs <= atMs }
                .sortedWith(compareByDescending<SimRow> { it.firstSeenMs }.thenByDescending { it.id })
                .firstOrNull()?.id
        }
    }

    override suspend fun slotForSimId(id: Long): SimSlot? =
        db.read { sims[id]?.slot?.takeIf { it >= 0 }?.let { SimSlot(it) } }

    override suspend fun sim(id: Long): SimRow? = db.read { sims[id] }

    override suspend fun simByIccidHash(iccidHash: String): SimRow? =
        db.read { sims.values().firstOrNull { it.iccidHash == iccidHash } }

    override fun observeSims(): Flow<List<SimRow>> = db.observe { sims.values() }

    override suspend fun putMeta(key: String, value: String) = db.write { schemaMeta.put(SchemaMetaRow(key, value)) }

    override suspend fun meta(key: String): String? = db.read { schemaMeta[key]?.value }

    override suspend fun insertEvents(rows: List<EventRow>): List<Long> = db.write { insertEventsInto(rows) }

    override suspend fun event(id: Long): EventRow? = db.read { events[id] }

    override suspend fun eventsByIds(ids: Collection<Long>): List<EventRow> =
        db.read { ids.toSet().mapNotNull { events[it] }.sortedWith(byTime) }

    override suspend fun eventsBetween(
        fromMs: Long,
        toMs: Long,
        simId: Long?,
        types: Set<Int>?,
        limit: Int,
    ): List<EventRow> = db.read {
        events.values()
            .filter { inRange(it.tsMs, fromMs, toMs) }
            .filter { simId == null || it.simId == simId }
            .filter { types == null || it.type in types }
            .sortedWith(byTime)
            .take(limit)
    }

    override suspend fun eventsForCell(cellKey: String, fromMs: Long, toMs: Long): List<EventRow> = db.read {
        events.values().filter { it.cellKey == cellKey && inRange(it.tsMs, fromMs, toMs) }.sortedWith(byTime)
    }

    override suspend fun lastSeq(bootId: String, source: Int): Long? =
        db.read { events.values().filter { it.bootId == bootId && it.source == source }.maxOfOrNull { it.seq } }

    override fun observeLatest(limit: Int): Flow<List<EventRow>> =
        db.observe { events.values().sortedWith(byTime.reversed()).take(limit) }
}

/** Inserts events, ignoring rows whose (bootId, source, seq) exists. Shared with the batching writer. */
internal fun Tables.insertEventsInto(rows: List<EventRow>): List<Long> {
    rows.forEach { checkSim(it.simId, "events") }
    return rows.map { row ->
        val duplicate = events.values().any { it.bootId == row.bootId && it.source == row.source && it.seq == row.seq }
        if (duplicate) -1L else events.insert(row)
    }
}

/** Inserts raw frames, ignoring rows whose (bootId, rawRef) exists. Shared with the batching writer. */
internal fun Tables.insertFramesInto(rows: List<RawFrameRow>): List<Long> = rows.map { row ->
    val duplicate = rawFrames.values().any { it.bootId == row.bootId && it.rawRef == row.rawRef }
    if (duplicate) -1L else rawFrames.insert(row)
}

/** In-memory [RawDao]. */
class FakeRawDao(private val db: FakeDatabase = FakeDatabase()) : RawDao {
    override suspend fun insertFrames(rows: List<RawFrameRow>): List<Long> = db.write { insertFramesInto(rows) }

    override suspend fun framesByRefs(bootId: String, rawRefs: Collection<Long>): List<RawFrameRow> = db.read {
        val refs = rawRefs.toSet()
        rawFrames.values().filter { it.bootId == bootId && it.rawRef in refs }.sortedWith(compareBy({ it.tsMs }, { it.id }))
    }

    override suspend fun framesBetween(fromMs: Long, toMs: Long): List<RawFrameRow> = db.read {
        rawFrames.values().filter { inRange(it.tsMs, fromMs, toMs) }.sortedWith(compareBy({ it.tsMs }, { it.id }))
    }

    override suspend fun insertSlice(row: RawSliceRow): Long = db.write {
        checkIncident(row.incidentId, "raw_slices")
        rawSlices.insert(row)
    }

    override suspend fun updateSlice(row: RawSliceRow): Boolean = db.write {
        checkIncident(row.incidentId, "raw_slices")
        rawSlices.replace(row)
    }

    override suspend fun deleteSlice(id: Long): Boolean = db.write { rawSlices.delete(id) }

    override suspend fun slice(id: Long): RawSliceRow? = db.read { rawSlices[id] }

    override suspend fun slicesBetween(fromMs: Long, toMs: Long): List<RawSliceRow> = db.read {
        rawSlices.values().filter { overlaps(it.fromMs, it.toMs, fromMs, toMs) }.sortedWith(compareBy({ it.fromMs }, { it.id }))
    }

    override suspend fun slicesForIncident(incidentId: Long): List<RawSliceRow> =
        db.read { rawSlices.values().filter { it.incidentId == incidentId } }

    override suspend fun unpinnedSliceBytes(): Long =
        db.read { rawSlices.values().filter { it.incidentId == null }.sumOf { it.sizeBytes } }

    override fun observeSlices(): Flow<List<RawSliceRow>> =
        db.observe { rawSlices.values().sortedWith(compareBy<RawSliceRow>({ it.createdMs }, { it.id }).reversed()) }
}

/** In-memory [PinDao]. */
class FakePinDao(private val db: FakeDatabase = FakeDatabase()) : PinDao {
    private val byStart = compareBy<PinRow>({ it.fromMs }, { it.id })

    override suspend fun insertPin(row: PinRow): Long = db.write {
        checkIncident(row.incidentId, "pins")
        checkSim(row.simId, "pins")
        pins.insert(row)
    }

    override suspend fun deletePin(id: Long): Boolean = db.write { pins.delete(id) }

    override suspend fun pinsOverlapping(fromMs: Long, toMs: Long): List<PinRow> =
        db.read { pins.values().filter { overlaps(it.fromMs, it.toMs, fromMs, toMs) }.sortedWith(byStart) }

    override suspend fun pinsForIncident(incidentId: Long): List<PinRow> =
        db.read { pins.values().filter { it.incidentId == incidentId }.sortedWith(byStart) }

    override fun observePins(): Flow<List<PinRow>> = db.observe { pins.values().sortedWith(byStart) }

    override suspend fun insertPinnedEvents(rows: List<PinnedEventRow>) = db.write {
        rows.forEach {
            checkIncident(it.incidentId, "pinned_events")
            checkEvent(it.eventId, "pinned_events")
        }
        rows.forEach { pinnedEvents.putIfAbsent(it) }
    }

    override suspend fun pinnedEventIds(incidentId: Long): List<Long> =
        db.read { pinnedEvents.values().filter { it.incidentId == incidentId }.map { it.eventId }.sorted() }

    override suspend fun isEventPinned(eventId: Long): Boolean =
        db.read { pinnedEvents.values().any { it.eventId == eventId } }
}
