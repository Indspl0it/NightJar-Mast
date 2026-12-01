package dev.nightjar.mast.recorder.replay.source

import dev.nightjar.mast.recorder.events.RecordedEvent

/**
 * One boot of the phone that has recorded events in a range.
 *
 * @property bootId the boot ID, or [RecordedEvent.UNKNOWN_BOOT_ID] for events recorded without one.
 * @property firstMs the lowest wall-clock time of the boot's events in the range.
 */
data class RecordedBoot(val bootId: String, val firstMs: Long)

/**
 * The position of an event inside one boot. Events of a boot are ordered by [tsElapsedNs], then
 * [seq], then [source]. The boot ID, the source and the sequence number together are unique.
 */
data class EventPosition(val tsElapsedNs: Long, val seq: Long, val source: Int) : Comparable<EventPosition> {
    override fun compareTo(other: EventPosition): Int =
        compareValuesBy(this, other, EventPosition::tsElapsedNs, EventPosition::seq, EventPosition::source)

    companion object {
        /** The position of [event]. */
        fun of(event: RecordedEvent): EventPosition = EventPosition(event.tsElapsedNs, event.seq, event.source)
    }
}

/**
 * One `monitoring_gaps` row: a time without recording.
 *
 * @property startMs the gap start, wall-clock milliseconds.
 * @property endMs the gap end, or null while the gap is open.
 * @property cause the cause key of the store, for example `bridge_down` or `reboot`.
 * @property sim the SIM slot of the gap, or null for a gap of the whole phone.
 */
data class RecordedGap(val startMs: Long, val endMs: Long?, val cause: String, val sim: Int?)

/**
 * Where the recorded event source reads. The app binds it to the store's events and gaps tables.
 * Every call reads only. A failed read throws.
 *
 * The time range of each call is [fromMs] inclusive to [toMs] exclusive, on the wall-clock time of
 * the rows. An empty [sims] set means every SIM. A device-wide event (SIM -1) always matches.
 */
interface RecordedEventReader {
    /** The boots that have at least one event in the range, in any order. */
    suspend fun boots(fromMs: Long, toMs: Long, sims: Set<Int>): List<RecordedBoot>

    /**
     * At most [limit] events of [bootId] in the range, ordered by [EventPosition], each after
     * [after] when it is not null.
     */
    suspend fun events(
        bootId: String,
        fromMs: Long,
        toMs: Long,
        sims: Set<Int>,
        after: EventPosition?,
        limit: Int,
    ): List<RecordedEvent>

    /** The gaps that overlap the range, in any order. */
    suspend fun gaps(fromMs: Long, toMs: Long): List<RecordedGap>
}
