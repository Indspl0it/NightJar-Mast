package dev.nightjar.mast.store.db

import dev.nightjar.mast.store.api.PinDao
import dev.nightjar.mast.store.api.PinReason
import dev.nightjar.mast.store.api.PinRepository
import dev.nightjar.mast.store.api.PinRow
import dev.nightjar.mast.store.api.PinnedEventRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [PinRepository] over the `pins` and `pinned_events` tables.
 *
 * Rules:
 * - A range runs from `fromMs` to `toMs`, both included. A range with `fromMs > toMs` is refused
 *   with [IllegalArgumentException]. A range of one instant (`fromMs == toMs`) is allowed.
 * - Pinning is idempotent. A second request for the same incident, range, SIM and reason returns
 *   the id of the pin that exists and adds no row. A [Mutex] makes check and insert one step for
 *   this instance; the app has one instance (a Hilt singleton).
 * - An incident id that does not exist fails with the database foreign-key error. Nothing is written.
 * - [pinEvents] ignores an empty collection and pairs that are already pinned. An unknown incident
 *   or event fails with the foreign-key error, and then no pair of that call is written.
 * - [unpin] returns false for an unknown id, also when the pin was removed before.
 * - [isPinned] with a null SIM asks about device-wide rows: only pins for all SIMs cover them.
 *   With a SIM, pins for that SIM and pins for all SIMs cover the time.
 * - Deleting an incident deletes its window pins and event pins (foreign keys with cascade).
 */
class RoomPinRepository(
    private val pins: PinDao,
    private val nowMs: () -> Long,
) : PinRepository {

    private val writeLock = Mutex()

    override suspend fun pinIncidentWindow(incidentId: Long, fromMs: Long, toMs: Long, simId: Long?): Long =
        pin(incidentId, fromMs, toMs, simId, PinReason.INCIDENT_WINDOW)

    override suspend fun pinRange(fromMs: Long, toMs: Long, simId: Long?): Long =
        pin(null, fromMs, toMs, simId, PinReason.USER)

    override suspend fun pinEvents(incidentId: Long, eventIds: Collection<Long>) {
        val distinct = eventIds.distinct()
        if (distinct.isEmpty()) return
        writeLock.withLock {
            pins.insertPinnedEvents(distinct.map { PinnedEventRow(incidentId, it) })
        }
    }

    override suspend fun unpin(pinId: Long): Boolean = writeLock.withLock { pins.deletePin(pinId) }

    override suspend fun isPinned(tsMs: Long, simId: Long?): Boolean =
        pins.pinsOverlapping(tsMs, endExclusive(tsMs)).any { it.covers(tsMs, simId) }

    override fun observePins(): Flow<List<PinRow>> = pins.observePins()

    private suspend fun pin(incidentId: Long?, fromMs: Long, toMs: Long, simId: Long?, reason: String): Long {
        require(fromMs <= toMs) { "A pin must not end before it starts" }
        return writeLock.withLock {
            val existing = pins.pinsOverlapping(fromMs, endExclusive(toMs)).firstOrNull {
                it.incidentId == incidentId && it.fromMs == fromMs && it.toMs == toMs &&
                    it.simId == simId && it.reason == reason
            }
            existing?.id ?: pins.insertPin(
                PinRow(
                    incidentId = incidentId,
                    fromMs = fromMs,
                    toMs = toMs,
                    simId = simId,
                    reason = reason,
                    createdMs = nowMs().coerceAtLeast(0L),
                ),
            )
        }
    }

    /**
     * The DAO range query is half-open (`from_ms < end`), and pin ends are included. The end one
     * past [ms] finds a pin that starts at [ms]. At [Long.MAX_VALUE] it stays at the maximum.
     */
    private fun endExclusive(ms: Long): Long = if (ms == Long.MAX_VALUE) ms else ms + 1
}
