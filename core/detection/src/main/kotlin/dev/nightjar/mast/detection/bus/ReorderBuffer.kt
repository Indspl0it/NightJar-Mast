package dev.nightjar.mast.detection.bus

import nightjar.contract.v1.NormalizedEvent
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicLong

/** Counters that all SIM lanes of one bus share. */
internal class ReorderCounters {
    /** Events delivered with the late flag. */
    val late: AtomicLong = AtomicLong()

    /** Events released before their window ended because the lane buffer was full. */
    val forced: AtomicLong = AtomicLong()

    /** Events whose time was more than one window ahead of the clock. Also counted in [late]. */
    val clockAhead: AtomicLong = AtomicLong()
}

/**
 * The reorder buffer of one SIM lane. Only the lane coroutine uses it, so it has no lock.
 *
 * An event waits until it is more than one window old, measured from the earlier of its own time
 * and its arrival time, so no event waits longer than one window (plus one nanosecond). The
 * buffer then releases events in [EventOrder]; events with equal keys keep their arrival order.
 * The delivered events that are not marked late are always in [EventOrder].
 *
 * An event is delivered at once with the late flag when:
 * - it is older than the window when it arrives,
 * - an event that sorts after it was already delivered, or
 * - its time is more than one window ahead of the clock. Such an event would otherwise push the
 *   lane order into the future and make the next events late.
 *
 * With a window of 0 the buffer holds nothing: events go out in arrival order, and only an event
 * that sorts before an already delivered event is marked late.
 *
 * When the buffer holds more than [maxEvents], it releases its earliest event at once and counts
 * it in [ReorderCounters.forced].
 */
internal class ReorderBuffer(
    private val windowNs: Long,
    private val maxEvents: Int,
    private val counters: ReorderCounters,
) {
    init {
        require(windowNs >= 0) { "The reorder window cannot be negative: $windowNs" }
        require(maxEvents >= 1) { "The reorder buffer size must be 1 or more: $maxEvents" }
    }

    private class Held(val event: NormalizedEvent, val dueNs: Long, val arrival: Long)

    private val heap = PriorityQueue<Held>(
        Comparator<Held> { a, b -> EventOrder.compare(a.event, b.event) }.thenComparingLong { it.arrival },
    )
    private var arrivals: Long = 0L

    /** The last delivered event that was in order, or null before the first one. */
    private var lastInOrder: NormalizedEvent? = null

    /** The number of events that the buffer holds. */
    val size: Int
        get() = heap.size

    /** The time at which the earliest held event is due, or null when the buffer is empty. */
    fun nextDueNs(): Long? = heap.peek()?.dueNs

    /**
     * Takes [event], which arrives at [nowNs]. Returns the events to deliver now, in delivery
     * order: first the held events that are due, then [event] if it is late, then an event that
     * the size limit pushed out.
     */
    fun offer(event: NormalizedEvent, nowNs: Long): List<BusEnvelope> {
        val out = ArrayList<BusEnvelope>()
        releaseDueInto(nowNs, out)
        val ts = event.ts_elapsed_ns
        when {
            windowNs == 0L -> deliverNow(event, out, aged = false)
            ts > saturatingAdd(nowNs, windowNs) -> {
                counters.clockAhead.incrementAndGet()
                counters.late.incrementAndGet()
                out.add(BusEnvelope(event, late = true))
            }
            ts < saturatingSub(nowNs, windowNs) -> deliverNow(event, out, aged = true)
            isBeforeLast(event) -> deliverNow(event, out, aged = false)
            else -> hold(event, nowNs, out)
        }
        return out
    }

    /** Returns the held events that are due at [nowNs], in delivery order. */
    fun releaseDue(nowNs: Long): List<BusEnvelope> {
        val out = ArrayList<BusEnvelope>()
        releaseDueInto(nowNs, out)
        return out
    }

    private fun hold(event: NormalizedEvent, nowNs: Long, out: MutableList<BusEnvelope>) {
        // Due one nanosecond after the window ends: an event that arrives exactly one window after
        // its time is still on time, so a held event with the same time must still wait for it.
        val dueNs = saturatingAdd(saturatingAdd(minOf(event.ts_elapsed_ns, nowNs), windowNs), 1L)
        heap.add(Held(event, dueNs, arrivals))
        arrivals = arrivals.saturatingInc()
        if (heap.size > maxEvents) {
            val earliest = heap.poll() ?: return
            counters.forced.incrementAndGet()
            releaseInOrder(earliest.event, out)
        }
    }

    /**
     * Delivers [event] at once. It is late when it is [aged] or when it sorts before the last
     * delivered event. An aged event that still sorts after the last one keeps the order, so it
     * moves the order forward. Every held event sorts after it, because a held event is newer than
     * the window.
     */
    private fun deliverNow(event: NormalizedEvent, out: MutableList<BusEnvelope>, aged: Boolean) {
        val beforeLast = isBeforeLast(event)
        if (!beforeLast) lastInOrder = event
        val late = aged || beforeLast
        if (late) counters.late.incrementAndGet()
        out.add(BusEnvelope(event, late))
    }

    private fun releaseDueInto(nowNs: Long, out: MutableList<BusEnvelope>) {
        while (true) {
            val head = heap.peek() ?: return
            if (head.dueNs > nowNs) return
            heap.poll()
            releaseInOrder(head.event, out)
        }
    }

    /** A held event never sorts before the last in-order event, so it is never late. */
    private fun releaseInOrder(event: NormalizedEvent, out: MutableList<BusEnvelope>) {
        lastInOrder = event
        out.add(BusEnvelope(event, late = false))
    }

    private fun isBeforeLast(event: NormalizedEvent): Boolean {
        val last = lastInOrder ?: return false
        return EventOrder.compare(event, last) < 0
    }
}
