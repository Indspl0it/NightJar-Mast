package dev.nightjar.mast.recorder.replay.source

import dev.nightjar.mast.recorder.events.RecordedEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import nightjar.contract.v1.NormalizedEvent
import javax.inject.Inject

/**
 * What a replay reads from the recorder.
 *
 * @property fromMs the start, wall-clock milliseconds, inclusive.
 * @property toMs the end, wall-clock milliseconds, exclusive.
 * @property sims the SIM slots. An empty set means every SIM. Device-wide events always count.
 */
data class ReplayRange(val fromMs: Long, val toMs: Long, val sims: Set<Int> = emptySet()) {
    init {
        require(fromMs in 0..toMs) { "A range starts at or before its end, at 0 or later." }
        require(sims.all { it >= 0 }) { "A SIM slot is 0 or more." }
    }
}

/** One item of a replay stream: a recorded event or a gap marker. */
sealed interface ReplayItem {
    /**
     * One recorded event.
     *
     * @property bootIndex the place of the event's boot in the stream, from 0.
     * @property row the stored row, for evidence.
     * @property event the normalized event, or null when the row does not decode. A consumer skips
     *   such an event and counts it.
     */
    data class Event(val bootIndex: Int, val row: RecordedEvent, val event: NormalizedEvent?) : ReplayItem

    /** A time without recording. Nothing that happened in it is known. */
    data class Gap(val gap: RecordedGap) : ReplayItem
}

/**
 * Reads recorded events for a replay, in order, with the monitoring gaps as explicit markers.
 *
 * - Boots come in the order of their first event's wall-clock time (then by boot ID). Inside a boot,
 *   events come in the order of their elapsed time, then sequence number, then source. The elapsed
 *   clock restarts at each boot, so it orders events only inside a boot.
 * - A gap marker comes just before the first event at or after the gap start. Gaps after the last
 *   event come at the end. A gap of a SIM that is not selected is left out. A gap of the whole phone
 *   is always in.
 * - The events are read in pages of [pageSize], so a long range does not fill memory.
 *
 * The source only reads. A failed read ends the flow with the error.
 */
class RecordedEventSource internal constructor(
    private val reader: RecordedEventReader,
    private val pageSize: Int,
) {
    @Inject
    constructor(reader: RecordedEventReader) : this(reader, DEFAULT_PAGE_SIZE)

    init {
        require(pageSize > 0) { "The page size must be positive." }
    }

    /** The events and gap markers of [range]. */
    fun replay(range: ReplayRange): Flow<ReplayItem> = flow {
        val gaps = ArrayDeque(
            reader.gaps(range.fromMs, range.toMs)
                .filter { gap -> inRange(gap, range) && (gap.sim == null || range.sims.isEmpty() || gap.sim in range.sims) }
                .distinct()
                .sortedWith(compareBy<RecordedGap> { it.startMs }.thenBy { it.endMs ?: Long.MAX_VALUE }.thenBy { it.cause }),
        )
        val boots = reader.boots(range.fromMs, range.toMs, range.sims)
            .sortedWith(compareBy<RecordedBoot> { it.firstMs }.thenBy { it.bootId })
            .distinctBy { it.bootId }
        boots.forEachIndexed { bootIndex, boot ->
            var after: EventPosition? = null
            while (true) {
                val cursor = after
                val page = reader.events(boot.bootId, range.fromMs, range.toMs, range.sims, cursor, pageSize)
                val ownBoot = page.filter { row -> row.bootId == boot.bootId }
                val fresh = ownBoot
                    .filter { row -> matches(row, range) && (cursor == null || EventPosition.of(row) > cursor) }
                    .sortedBy { EventPosition.of(it) }
                    .distinctBy { EventPosition.of(it) }
                for (row in fresh) {
                    while (true) {
                        val next = gaps.firstOrNull() ?: break
                        if (next.startMs > row.tsMs) break
                        emit(ReplayItem.Gap(gaps.removeFirst()))
                    }
                    emit(ReplayItem.Event(bootIndex, row, RecordedEventDecoder.decode(row)))
                }
                // A short page is the last one. A full page that does not move the cursor would loop: stop.
                if (page.size < pageSize) break
                val furthest = ownBoot.maxOfOrNull { EventPosition.of(it) } ?: break
                if (cursor != null && furthest <= cursor) break
                after = furthest
            }
        }
        gaps.forEach { emit(ReplayItem.Gap(it)) }
    }

    private fun matches(row: RecordedEvent, range: ReplayRange): Boolean =
        row.tsMs >= range.fromMs && row.tsMs < range.toMs &&
            (row.sim < 0 || range.sims.isEmpty() || row.sim in range.sims)

    private fun inRange(gap: RecordedGap, range: ReplayRange): Boolean =
        gap.startMs < range.toMs && (gap.endMs == null || gap.endMs >= range.fromMs)

    companion object {
        /** The events read per page. */
        const val DEFAULT_PAGE_SIZE: Int = 500
    }
}
