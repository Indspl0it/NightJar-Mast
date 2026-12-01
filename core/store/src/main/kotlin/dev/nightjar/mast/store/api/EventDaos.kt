package dev.nightjar.mast.store.api

import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow

// DAO contract shared by every interface in this package:
// - Time ranges are half open: `fromMs` inclusive, `toMs` exclusive.
// - A row with a start and an optional end overlaps a range when it starts before `toMs` and has
//   no end or ends at or after `fromMs`.
// - Lists are ordered by time ascending, then by id, unless the function says otherwise.
// - A Flow emits the current result when collected, then again after each write that changes it.
// - Batch inserts that ignore duplicates return -1 at the position of each ignored row.

/** The events table and the core tables events refer to (`sims`, `schema_meta`). */
interface EventDao {
    /** Inserts the SIM, or updates the row with the same ICCID hash. Returns the row id. */
    suspend fun upsertSim(sim: SimRow): Long

    /**
     * Gives the SIM row [id] the ICCID hash [newHash], keeping its id, so the samples and cells
     * that point at it stay with the SIM. Returns false when no row has [id] or another row
     * already has [newHash]. The default changes nothing and returns false.
     */
    suspend fun rekeySim(id: Long, newHash: String): Boolean = false

    suspend fun sim(id: Long): SimRow?

    suspend fun simByIccidHash(iccidHash: String): SimRow?

    /** All SIMs, ordered by id. */
    fun observeSims(): Flow<List<SimRow>>

    /**
     * The id of the SIM that was in [slot] at [atMs], or null when none is known.
     *
     * The answer uses the current `slot` of each `sims` row only. The store keeps no slot history, so a
     * SIM that held the slot earlier and moved is not found. Callers resolve the id at write time, when
     * the slot is current, and store the id. Of the SIMs that hold [slot] and were first seen at or
     * before [atMs], the one first seen last wins, then the one with the higher id. A SIM whose
     * `lastSeenMs` is before [atMs] still counts, because the SIM may be in the slot now. A removed SIM
     * has no slot, so it never matches. [SimSlot.DEVICE] is not a SIM and
     * always gives null.
     */
    suspend fun simIdForSlot(slot: SimSlot, atMs: Long): Long?

    /**
     * The slot that the SIM [id] holds now, or null when the SIM is unknown or removed (its `slot` is
     * null). The result is never [SimSlot.DEVICE].
     */
    suspend fun slotForSimId(id: Long): SimSlot?

    suspend fun putMeta(key: String, value: String)

    suspend fun meta(key: String): String?

    /** Inserts events. A row with an existing (bootId, source, seq) is ignored. */
    suspend fun insertEvents(rows: List<EventRow>): List<Long>

    suspend fun event(id: Long): EventRow?

    /** The events with these ids, ordered by time. Unknown ids are skipped. */
    suspend fun eventsByIds(ids: Collection<Long>): List<EventRow>

    /**
     * Events in the range, optionally for one SIM and a set of body types, at most [limit] rows.
     * A null [simId] means all SIMs. A null [types] means all types.
     */
    suspend fun eventsBetween(
        fromMs: Long,
        toMs: Long,
        simId: Long? = null,
        types: Set<Int>? = null,
        limit: Int = Int.MAX_VALUE,
    ): List<EventRow>

    suspend fun eventsForCell(cellKey: String, fromMs: Long, toMs: Long): List<EventRow>

    /** The highest sequence stored for one source in one boot, or null. */
    suspend fun lastSeq(bootId: String, source: Int): Long?

    /** The newest [limit] events, newest first. */
    fun observeLatest(limit: Int): Flow<List<EventRow>>
}

/** Raw evidence: frames copied from the bridge ring, and capture slices. */
interface RawDao {
    /** Inserts frames. A row with an existing (bootId, rawRef) is ignored. */
    suspend fun insertFrames(rows: List<RawFrameRow>): List<Long>

    /** The frames of one boot with these ring references, ordered by time. */
    suspend fun framesByRefs(bootId: String, rawRefs: Collection<Long>): List<RawFrameRow>

    suspend fun framesBetween(fromMs: Long, toMs: Long): List<RawFrameRow>

    suspend fun insertSlice(row: RawSliceRow): Long

    /** Replaces the slice with the same id. Returns false when no such slice exists. */
    suspend fun updateSlice(row: RawSliceRow): Boolean

    /** Deletes the row of slice [id]. Returns false when no such slice exists. The caller deletes the file. */
    suspend fun deleteSlice(id: Long): Boolean

    suspend fun slice(id: Long): RawSliceRow?

    /** Slices that overlap the range, ordered by start. */
    suspend fun slicesBetween(fromMs: Long, toMs: Long): List<RawSliceRow>

    suspend fun slicesForIncident(incidentId: Long): List<RawSliceRow>

    /** Total size of the slices with no incident. Retention caps this value. */
    suspend fun unpinnedSliceBytes(): Long

    /** All slices, newest first. */
    fun observeSlices(): Flow<List<RawSliceRow>>
}

/** Retention exemptions: pinned ranges and pinned events. */
interface PinDao {
    suspend fun insertPin(row: PinRow): Long

    /** Returns false when no such pin exists. */
    suspend fun deletePin(id: Long): Boolean

    /** Pins that overlap the range, ordered by start. */
    suspend fun pinsOverlapping(fromMs: Long, toMs: Long): List<PinRow>

    suspend fun pinsForIncident(incidentId: Long): List<PinRow>

    /** All pins, ordered by start. */
    fun observePins(): Flow<List<PinRow>>

    /** Pins single events to an incident. Existing pairs are ignored. */
    suspend fun insertPinnedEvents(rows: List<PinnedEventRow>)

    /** Event ids pinned to the incident, ascending. */
    suspend fun pinnedEventIds(incidentId: Long): List<Long>

    suspend fun isEventPinned(eventId: Long): Boolean
}
