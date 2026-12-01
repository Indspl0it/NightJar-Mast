package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.recorder.location.LocationFix
import dev.nightjar.mast.recorder.location.LocationFixWriter
import dev.nightjar.mast.recorder.nettypespan.NetTypeSpanChange
import dev.nightjar.mast.recorder.nettypespan.NetTypeSpanWriter
import dev.nightjar.mast.recorder.nettypespan.OpenSpansClosed
import dev.nightjar.mast.recorder.nettypespan.SpanClosed
import dev.nightjar.mast.recorder.nettypespan.SpanOpened
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.SampleDao
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * Queues each location fix as one `location_fixes` row on the batching writer, with the location
 * class. The table has no SIM column. The rows stay on the phone.
 */
class StoreLocationFixWriter @Inject constructor(
    private val writer: BatchingWriter,
) : LocationFixWriter {

    private val dropped = AtomicLong()

    /** Fixes that the batching writer did not take. */
    val droppedCount: Long get() = dropped.get()

    override fun offer(fix: LocationFix): Boolean {
        val accepted = writer.offer(QueuedRow.Location(toRow(fix)))
        if (!accepted) dropped.incrementAndGet()
        return accepted
    }

    internal companion object {
        fun toRow(fix: LocationFix): LocationFixRow = LocationFixRow(
            tsMs = fix.tsMs,
            lat = fix.lat,
            lon = fix.lon,
            accM = fix.accM,
            speedMps = fix.speedMps,
            provider = fix.provider,
            moving = fix.moving,
        )
    }
}

/**
 * Applies the network type span changes to `net_type_spans`, one at a time and in the order of
 * [offer], on the [queue]: the batching writer has no span row.
 *
 * - An open inserts a span with no end for the `sims` row of the slot. A SIM without a `sims` row
 *   gets no span, and the change is counted in [withoutSimRow].
 * - A close sets the end of the open span of the slot's SIM. The end is never before the start.
 *   With no open span, nothing changes.
 * - "Close all" ends the open span of every known `sims` row, also of SIMs that left their slot.
 */
class StoreNetTypeSpanWriter @Inject constructor(
    private val queue: SequentialStoreQueue,
    private val dao: SampleDao,
    private val sims: SimIdTable,
) : NetTypeSpanWriter {

    private val noSimRow = AtomicLong()
    private val dropped = AtomicLong()

    /** Changes for a SIM without a `sims` row. They changed nothing. */
    val withoutSimRow: Long get() = noSimRow.get()

    /** Changes that the queue did not take. */
    val droppedCount: Long get() = dropped.get()

    override fun offer(change: NetTypeSpanChange): Boolean {
        val tsMs = when (change) {
            is SpanOpened -> change.startMs
            is SpanClosed -> change.endMs
            is OpenSpansClosed -> change.endMs
        }
        val accepted = queue.offer(tsMs) { apply(change) }
        if (!accepted) dropped.incrementAndGet()
        return accepted
    }

    /** Applies one change now. The queue calls it in order. */
    internal suspend fun apply(change: NetTypeSpanChange) {
        // At start the first change comes before the sims rows are read: wait for them.
        sims.awaitLoaded()
        when (change) {
            is SpanOpened -> {
                val simId = simIdOrCount(change.sim.index) ?: return
                dao.insertSpan(
                    NetTypeSpanRow(
                        simId = simId,
                        startMs = change.startMs,
                        endMs = null,
                        netType = change.netType,
                        nrState = change.nrState,
                        cipher = change.cipher,
                        cellKey = change.cellKey,
                    ),
                )
            }
            is SpanClosed -> {
                val simId = simIdOrCount(change.sim.index) ?: return
                close(simId, change.endMs)
            }
            is OpenSpansClosed -> for (simId in sims.allIds()) close(simId, change.endMs)
        }
    }

    private suspend fun close(simId: Long, endMs: Long) {
        val open = dao.openSpan(simId) ?: return
        dao.closeSpan(open.id, maxOf(endMs, open.startMs))
    }

    private fun simIdOrCount(slot: Int): Long? {
        val simId = sims.simId(slot)
        if (simId == null) noSimRow.incrementAndGet()
        return simId
    }
}
