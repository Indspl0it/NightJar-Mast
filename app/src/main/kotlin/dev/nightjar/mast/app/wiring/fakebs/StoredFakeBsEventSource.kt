package dev.nightjar.mast.app.wiring.fakebs

import dev.nightjar.mast.oem.oplus.fakebs.FakeBsEventSource
import dev.nightjar.mast.oem.oplus.fakebs.StoredFakeBsEvent
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.EventRow
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext

/**
 * Reads the stored "fake base station blocked" events from the event store, newest first.
 *
 * The first read takes the events of the last [HISTORY_MS] in pages of [PAGE_SIZE]. Each later read
 * takes only the events since the newest one that it holds, minus [OVERLAP_MS] for rows that were
 * committed late. So a store write costs one small range query, not a scan of the whole history,
 * even though the event table changes with every event. Rows are merged by event ID, so the overlap
 * never counts a report twice.
 *
 * The class keeps state between reads and is not thread safe: use one instance for one sequential
 * reader. A read that fails or is cancelled leaves the held events and the cursor as they were.
 *
 * Bounds: at most [MAX_PAGES] pages per read, at most [MAX_HELD] events held. A report older than
 * [HISTORY_MS] is dropped. A SIM that left its slot gives a report with no SIM.
 *
 * @param events the event store.
 * @param io the context of the store reads.
 * @param nowMs the clock, in UTC epoch milliseconds.
 */
class StoredFakeBsEventSource(
    private val events: EventDao,
    private val io: CoroutineContext,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : FakeBsEventSource {
    private val held = HashMap<Long, StoredFakeBsEvent>()
    private var cursorMs: Long? = null

    override suspend fun newest(limit: Int): List<StoredFakeBsEvent> = withContext(io) {
        val now = nowMs()
        val oldest = now - HISTORY_MS
        val start = cursorMs?.let { (it - OVERLAP_MS).coerceAtLeast(oldest) } ?: oldest
        val slots = HashMap<Long, Int?>()
        val fresh = ArrayList<StoredFakeBsEvent>()
        var newestSeen = cursorMs
        var pageFrom = start
        var pages = 0
        while (pages < MAX_PAGES) {
            val rows = events.eventsBetween(
                fromMs = pageFrom,
                toMs = Long.MAX_VALUE,
                simId = null,
                types = setOf(FAKE_BS_BLOCKED_FIELD),
                limit = PAGE_SIZE,
            )
            for (row in rows) {
                fresh += row.toStored(slots)
                if (newestSeen == null || row.tsMs > newestSeen) newestSeen = row.tsMs
            }
            pages++
            if (rows.size < PAGE_SIZE) break
            // Rows come oldest first. The next page starts at the last time seen. When a whole page has
            // one time, the next page starts one millisecond later, so the loop always moves on.
            val last = rows.last().tsMs
            pageFrom = if (last <= pageFrom) last + 1 else last
        }
        // The reads are done. Only now does the held set change, so a cancelled read changes nothing.
        for (event in fresh) held[event.id] = event
        held.values.removeAll { it.tsMs < oldest }
        trimHeld()
        cursorMs = newestSeen ?: cursorMs
        held.values.sortedWith(NEWEST_FIRST).take(limit.coerceAtLeast(0))
    }

    private suspend fun EventRow.toStored(slots: MutableMap<Long, Int?>): StoredFakeBsEvent {
        val slot = simId?.let { simKey -> slots.getOrPut(simKey) { events.slotForSimId(simKey)?.index } }
        return StoredFakeBsEvent(id = id, tsMs = tsMs, simSlot = slot, payload = payload.toByteArray())
    }

    private fun trimHeld() {
        if (held.size <= MAX_HELD) return
        val keep = held.values.sortedWith(NEWEST_FIRST).take(MAX_HELD)
        held.clear()
        for (event in keep) held[event.id] = event
    }

    companion object {
        /**
         * The field number of the blocked-base-station body in the normalized event contract. The
         * store keeps this number in the `type` column of an event row.
         */
        const val FAKE_BS_BLOCKED_FIELD: Int = 26

        /** The reports that the card can reach back to: 90 days. */
        const val HISTORY_MS: Long = 90L * 24 * 60 * 60 * 1000

        /** The overlap of a later read with the one before: one minute. */
        const val OVERLAP_MS: Long = 60_000L

        /** The rows of one store query. */
        const val PAGE_SIZE: Int = 500

        /** The most pages of one read. */
        const val MAX_PAGES: Int = 20

        /** The most events held between reads. */
        const val MAX_HELD: Int = 1_000

        private val NEWEST_FIRST: Comparator<StoredFakeBsEvent> =
            compareByDescending<StoredFakeBsEvent> { it.tsMs }.thenByDescending { it.id }
    }
}
