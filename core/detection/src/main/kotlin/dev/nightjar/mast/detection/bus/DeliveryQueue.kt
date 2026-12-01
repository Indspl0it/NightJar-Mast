package dev.nightjar.mast.detection.bus

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel

/** One queued event and the bus time at which its lane released it. */
internal class Delivery(val envelope: BusEnvelope, val releasedNs: Long)

/**
 * The bounded queues of one subscriber: one queue per SIM lane. Each lane puts its events in its
 * own queue, in lane order, so the order per SIM is kept. One consumer takes them out.
 *
 * Because each lane has its own queue, a full queue holds only the lane that fills it. The other
 * lanes go on putting events for the same subscriber.
 *
 * [take] returns the queued event with the oldest release time over all lanes. Equal release
 * times go in put order.
 *
 * When the queue of a lane is full, [put] waits for space ([DeliveryPolicy.BLOCKING_SUSPEND]) or
 * removes the oldest event of that lane and counts it in [dropped] ([DeliveryPolicy.DROP_OLDEST]).
 * After [close], [put] refuses events and [take] returns null; the queued events are discarded
 * and counted in [discardedOnClose].
 *
 * @param capacityPerLane The size of the queue of each lane. The lane count of the bus is bounded,
 *   so the total size is bounded too.
 */
internal class DeliveryQueue(
    private val capacityPerLane: Int,
    private val policy: DeliveryPolicy,
) {
    init {
        require(capacityPerLane >= 1) { "The queue size must be 1 or more: $capacityPerLane" }
    }

    private class LaneQueue {
        val items = ArrayDeque<Ordered>()

        // Wakes the lane when its queue has space again. Only the lane coroutine waits on it.
        val spaceSignal = Channel<Unit>(Channel.CONFLATED)
    }

    private class Ordered(val delivery: Delivery, val order: Long)

    private val lock = Any()
    private val lanes = HashMap<Int, LaneQueue>()
    private var closed = false
    private var total = 0
    private var putCount = 0L
    private var droppedCount = 0L
    private var discardedCount = 0L

    // Wakes the consumer. It always checks the queues again under the lock after it wakes, so a
    // merged or extra signal is harmless.
    private val itemSignal = Channel<Unit>(Channel.CONFLATED)

    /** The events that [DeliveryPolicy.DROP_OLDEST] removed. */
    val dropped: Long
        get() = synchronized(lock) { droppedCount }

    /** The events that were still queued when the queue closed. */
    val discardedOnClose: Long
        get() = synchronized(lock) { discardedCount }

    /** The number of queued events over all lanes. */
    val size: Int
        get() = synchronized(lock) { total }

    /** The oldest release time of a queued event, or null when every lane queue is empty. */
    fun oldestReleasedNs(): Long? = synchronized(lock) { oldestLane()?.items?.firstOrNull()?.delivery?.releasedNs }

    /** Puts [delivery] in the queue of lane [laneKey]. Returns false when the queue is closed. */
    suspend fun put(laneKey: Int, delivery: Delivery): Boolean {
        while (true) {
            val full = synchronized(lock) {
                if (closed) return false
                val lane = lanes.getOrPut(laneKey) { LaneQueue() }
                when {
                    lane.items.size < capacityPerLane -> {
                        add(lane, delivery)
                        null
                    }
                    policy == DeliveryPolicy.DROP_OLDEST -> {
                        lane.items.removeFirstOrNull()?.let { total-- }
                        droppedCount = droppedCount.saturatingInc()
                        add(lane, delivery)
                        null
                    }
                    else -> lane
                }
            }
            if (full == null) {
                itemSignal.trySend(Unit)
                return true
            }
            awaitSpace(full)
        }
    }

    /**
     * Takes the queued event with the oldest release time. Suspends while every lane queue is
     * empty. Returns null after [close].
     */
    suspend fun take(): Delivery? {
        while (true) {
            var freed: LaneQueue? = null
            val next = synchronized(lock) {
                if (closed) return null
                val lane = oldestLane()
                val item = lane?.items?.removeFirstOrNull()
                if (item != null) {
                    total--
                    freed = lane
                }
                item
            }
            if (next != null) {
                freed?.spaceSignal?.trySend(Unit)
                return next.delivery
            }
            if (itemSignal.receiveCatching().isClosed) return null
        }
    }

    /** Closes the queue, discards the queued events and wakes every waiter. Safe to call twice. */
    fun close() {
        val signals = synchronized(lock) {
            if (closed) return
            closed = true
            discardedCount += total
            total = 0
            lanes.values.onEach { it.items.clear() }.map { it.spaceSignal }
        }
        itemSignal.close()
        for (signal in signals) signal.close()
    }

    /** Called under [lock]. */
    private fun add(lane: LaneQueue, delivery: Delivery) {
        lane.items.addLast(Ordered(delivery, putCount))
        putCount = putCount.saturatingInc()
        total++
    }

    /** Called under [lock]. The lane whose head has the oldest release time, then the oldest put. */
    private fun oldestLane(): LaneQueue? {
        var best: LaneQueue? = null
        var bestHead: Ordered? = null
        for (lane in lanes.values) {
            val head = lane.items.firstOrNull() ?: continue
            val current = bestHead
            val older = current == null ||
                head.delivery.releasedNs < current.delivery.releasedNs ||
                (head.delivery.releasedNs == current.delivery.releasedNs && head.order < current.order)
            if (older) {
                best = lane
                bestHead = head
            }
        }
        return best
    }

    private suspend fun awaitSpace(lane: LaneQueue) {
        try {
            lane.spaceSignal.receiveCatching()
        } catch (e: CancellationException) {
            // Pass a signal that this cancelled waiter may have taken on to the next waiter.
            lane.spaceSignal.trySend(Unit)
            throw e
        }
    }
}
