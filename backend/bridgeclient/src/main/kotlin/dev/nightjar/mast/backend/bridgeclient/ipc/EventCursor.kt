package dev.nightjar.mast.backend.bridgeclient.ipc

import nightjar.contract.v1.EventBatch
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source

/**
 * Tracks which bridge events the client has, so that a reconnect resumes without a duplicate and
 * without a silent loss.
 *
 * Sequence numbers here are ring sequence numbers from `EventBatch.first_seq` and
 * `EventBatch.last_seq`, not `NormalizedEvent.seq`. The ring also holds other record kinds, so
 * the events of one batch do not always have consecutive ring numbers. The client therefore
 * acknowledges whole batches: a batch counts as received only after all its events are handed
 * on, and the next connection asks for `last_seq + 1`.
 *
 * Not thread-safe. The client uses it from its reader coroutine only.
 */
class EventCursor {
    /** First ring sequence number that the client still needs. Null before the first plan. */
    var nextSeq: Long? = null
        private set

    /** Batches dropped because the client already had all their events. */
    var duplicateBatches: Long = 0
        private set

    /** Batches that started before [nextSeq] but ended after it. They were handed on whole. */
    var overlappingBatches: Long = 0
        private set

    /** `MonitoringGap` markers from the bridge. */
    var gapMarkers: Long = 0
        private set

    /**
     * Ring numbers skipped without a `MonitoringGap` marker. Other record kinds in the ring
     * also skip numbers, so this is a diagnostic value, not a count of lost events. With a
     * ring that holds only events it stays 0 apart from the ranges that a marker reports.
     */
    var unexplainedSkippedSeqs: Long = 0
        private set

    /** Events that the bridge dropped before they reached the ring, from `EventBatch.dropped`. */
    var droppedByBridge: Long = 0
        private set

    /** Batches with events that have no ring number, other than `MonitoringGap` markers. */
    var unnumberedEvents: Long = 0
        private set

    /**
     * Chooses `Subscribe.from_seq` from the ring range in `HelloAck`, and moves the cursor to it.
     *
     * - First connection: start just after the newest event in the ring, or at the oldest event
     *   when the ring is empty. No event between `HelloAck` and `Subscribe` is lost. When the
     *   ring holds events, the plan reports [ResumePlan.historyUnknown].
     * - Later connection: resume at [nextSeq].
     * - When the ring ends before [nextSeq], or is empty although events came before, the bridge
     *   started a new ring. The plan then starts at the oldest event and reports the reset, so
     *   that the client publishes a gap marker for the events that are gone.
     *
     * @param ringLast `HelloAck.ring_last_seq`, null when the ring is empty. Never negative.
     */
    fun planResume(ringLast: Long?): ResumePlan {
        val next = nextSeq
        val plan = when {
            next == null -> ResumePlan(
                fromSeq = if (ringLast == null) 0L else ringLast + 1,
                ringReset = false,
                historyUnknown = ringLast != null,
            )
            ringLast == null -> ResumePlan(fromSeq = 0L, ringReset = next > 0L)
            ringLast < next - 1 -> ResumePlan(fromSeq = 0L, ringReset = true)
            else -> ResumePlan(fromSeq = next, ringReset = false)
        }
        nextSeq = plan.fromSeq
        return plan
    }

    /**
     * Checks one batch and returns the events to hand on.
     *
     * The cursor does not move here. The caller calls [commit] with [BatchVerdict.ackTo] after
     * it handed on all events, so a batch that was not handed on comes again after a reconnect.
     */
    fun check(batch: EventBatch): BatchVerdict {
        if (batch.dropped != 0) {
            droppedByBridge += batch.dropped.toLong() and UINT32_MASK
        }
        val markers = batch.events.count { isGapMarker(it) }
        val first = batch.first_seq
        val last = batch.last_seq
        if (first == null && last == null) {
            gapMarkers += markers
            if (batch.events.size > markers) unnumberedEvents++
            return BatchVerdict(batch.events, ackTo = null, problem = null)
        }
        if (first == null || last == null || first < 0 || last < 0 || first > last || last == Long.MAX_VALUE) {
            return BatchVerdict(emptyList(), ackTo = null, problem = "batch_seq_invalid")
        }
        val next = nextSeq
        if (next != null && last < next) {
            duplicateBatches++
            return BatchVerdict(emptyList(), ackTo = null, problem = null)
        }
        gapMarkers += markers
        if (next != null) {
            if (first < next) {
                overlappingBatches++
            } else if (first > next && next > 0L && markers == 0) {
                // From 0 means "from the oldest event", so a later first number is no skip.
                unexplainedSkippedSeqs += first - next
            }
        }
        return BatchVerdict(batch.events, ackTo = last + 1, problem = null)
    }

    /** Records that all events of a batch were handed on. */
    fun commit(ackTo: Long?) {
        if (ackTo == null) return
        val next = nextSeq
        if (next == null || ackTo > next) nextSeq = ackTo
    }

    /**
     * Sets the resume point that a previous app process stored, before the first plan. A
     * negative value, or a call after the cursor has a value, does nothing.
     */
    fun restore(seq: Long) {
        if (nextSeq == null && seq >= 0L) nextSeq = seq
    }

    /**
     * Result of [planResume].
     *
     * @property fromSeq Value for `Subscribe.from_seq`. 0 means the oldest event in the ring.
     * @property ringReset True when events that the client did not receive are gone with an
     *   old ring.
     * @property historyUnknown True when no resume point is known and the ring holds events
     *   that the client skips. Nobody knows if an earlier app process received them.
     */
    data class ResumePlan(val fromSeq: Long, val ringReset: Boolean, val historyUnknown: Boolean = false)

    /**
     * Result of [check].
     *
     * @property events Events to hand on, in order.
     * @property ackTo Value for [commit] after the events are handed on. Null when the batch
     *   moves nothing.
     * @property problem Machine-readable code when the batch breaks the protocol. The caller then
     *   ends the connection and hands nothing on.
     */
    data class BatchVerdict(val events: List<NormalizedEvent>, val ackTo: Long?, val problem: String?)

    private companion object {
        const val UINT32_MASK = 0xFFFF_FFFFL

        fun isGapMarker(event: NormalizedEvent): Boolean =
            event.monitoring_gap != null && event.source == Source.SOURCE_BRIDGE
    }
}
