package dev.nightjar.mast.recorder.nettypespan

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.recorder.runtime.RowPriority

/** One change of the `net_type_spans` table. The app applies the changes in the order offered. */
sealed interface NetTypeSpanChange

/**
 * Opens a span: insert one `net_type_spans` row with no end. The recorder offers it only when the
 * SIM has no open span.
 *
 * @property sim the SIM slot. The app stores the id of the SIM in that slot.
 * @property startMs the span start, wall-clock milliseconds.
 * @property netType "nr", "lte", "umts", "gsm" or "none".
 * @property nrState "none", "nsa" or "sa".
 * @property cipher "on", "off" or "unknown".
 * @property cellKey the serving cell key at the start, or null when not known.
 */
data class SpanOpened(
    val sim: SimSlot,
    val startMs: Long,
    val netType: String,
    val nrState: String,
    val cipher: String,
    val cellKey: String?,
) : NetTypeSpanChange

/**
 * Closes the open span of [sim] at [endMs]. The app never sets an end before the span start. With
 * no open span, the change does nothing.
 */
data class SpanClosed(val sim: SimSlot, val endMs: Long) : NetTypeSpanChange

/**
 * Closes every open span, of every SIM, at [endMs]: spans that a previous run left open. Their real
 * end is not known. The app never sets an end before the span start.
 */
data class OpenSpansClosed(val endMs: Long) : NetTypeSpanChange

/**
 * Where the network-type span recorder writes. The app binds it to the batching writer with
 * [PRIORITY] and applies the changes in order.
 *
 * The recorder offers an open only after the close before it was accepted. So a dropped change
 * never gives two open spans for one SIM.
 */
interface NetTypeSpanWriter {
    /** Queues one change without suspending. Returns false when the change was dropped. */
    fun offer(change: NetTypeSpanChange): Boolean

    companion object {
        /** The queue priority of span changes: they are dropped last, with events. */
        val PRIORITY: RowPriority = RowPriority.EVENT
    }
}
