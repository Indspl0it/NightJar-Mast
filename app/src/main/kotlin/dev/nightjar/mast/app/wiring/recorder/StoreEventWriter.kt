package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.recorder.events.RecordedEvent
import dev.nightjar.mast.recorder.events.RecordedEventWriter
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.QueuedRow
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * Queues each recorded event as one `events` row on the store's batching writer, with the event
 * priority class: the last class that an overflow drops.
 *
 * The SIM slot of the event becomes the `sims` row id. An event of a SIM that has no `sims` row
 * yet keeps no SIM id, so the foreign key never points to a missing row. It is counted in
 * [withoutSimRow].
 */
class StoreEventWriter @Inject constructor(
    private val writer: BatchingWriter,
    private val sims: SimIdTable,
) : RecordedEventWriter {

    private val noSimRow = AtomicLong()
    private val dropped = AtomicLong()

    /** Events of a SIM slot that had no `sims` row. They were written without a SIM id. */
    val withoutSimRow: Long get() = noSimRow.get()

    /** Events that the batching writer did not take. */
    val droppedCount: Long get() = dropped.get()

    override fun offer(event: RecordedEvent): Boolean {
        // A queued event row has the event class, the same as RecordedEvent.priority.
        val accepted = writer.offer(QueuedRow.Event(toRow(event)))
        if (!accepted) dropped.incrementAndGet()
        return accepted
    }

    /** The `events` row of [event]. */
    internal fun toRow(event: RecordedEvent): EventRow {
        val simId = sims.simId(event.sim)
        if (simId == null && event.sim >= 0) noSimRow.incrementAndGet()
        return EventRow(
            bootId = event.bootId,
            source = event.source,
            seq = event.seq,
            tsElapsedNs = event.tsElapsedNs,
            tsMs = event.tsMs,
            simId = simId,
            confidence = event.confidence,
            backend = event.backend,
            type = event.type,
            schemaVersion = event.schemaVersion,
            payload = Blob.of(event.payload.toByteArray()),
            rawRefs = event.rawRefs?.let { Blob.of(it.toByteArray()) },
            qdbRef = null,
            cellKey = event.cellKey,
        )
    }
}
