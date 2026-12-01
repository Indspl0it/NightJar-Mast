package dev.nightjar.mast.detection.bus

import dev.nightjar.mast.core.api.event.EventFilter
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/**
 * Counters of one subscriber.
 *
 * @property delivered The events that the subscriber handled without an error.
 * @property dropped The events that a full [DeliveryPolicy.DROP_OLDEST] queue removed.
 * @property failures The events whose handler threw. The bus logs each failure and restarts the
 *   handler with the next queued event. The failed event is not delivered again.
 * @property overBudget The events whose handler took longer than the time budget. A handler that
 *   suspends past the budget is cancelled; its event counts here and not in [delivered].
 * @property queued The events that wait in the queue now.
 */
public data class SubscriptionStats(
    public val delivered: Long = 0,
    public val dropped: Long = 0,
    public val failures: Long = 0,
    public val overBudget: Long = 0,
    public val queued: Int = 0,
)

/**
 * A subscriber of a [ReorderingEventBus]. The bus creates it.
 *
 * @property name The name of the subscriber, for logs and the health screen. It never contains
 *   data from events.
 * @property filter The events that the subscriber receives.
 * @property policy How the queue acts when it is full.
 * @property capacity The size of the queue for each lane.
 */
public class BusSubscription internal constructor(
    public val name: String,
    public val filter: EventFilter,
    public val policy: DeliveryPolicy,
    public val capacity: Int,
) {
    internal val queue: DeliveryQueue = DeliveryQueue(capacity, policy)
    private val mutableStats = MutableStateFlow(SubscriptionStats())

    /** The coroutine that runs the handler, or null for a flow subscriber. */
    @Volatile internal var job: Job? = null

    @Volatile private var closedFlag = false

    /** The current counters of this subscriber. */
    public val stats: StateFlow<SubscriptionStats> = mutableStats.asStateFlow()

    /** True after [cancel], after the flow collection ended, or after the bus stopped. */
    public val isClosed: Boolean
        get() = closedFlag

    /**
     * Stops this subscriber. The queued events are discarded, and lanes that wait for space in
     * the queue go on at once. Safe to call more than once.
     */
    public fun cancel() {
        close()
        job?.cancel()
    }

    internal fun close() {
        closedFlag = true
        queue.close()
        refreshQueue()
    }

    internal fun onDelivered() {
        mutableStats.update { it.copy(delivered = it.delivered.saturatingInc()) }
        refreshQueue()
    }

    /** Counts a failed handler call and returns the new failure count. */
    internal fun onFailure(): Long {
        val next = mutableStats.updateAndGet { it.copy(failures = it.failures.saturatingInc()) }
        refreshQueue()
        return next.failures
    }

    /** Counts a handler call over the budget and returns the new count. */
    internal fun onOverBudget(): Long {
        val next = mutableStats.updateAndGet { it.copy(overBudget = it.overBudget.saturatingInc()) }
        refreshQueue()
        return next.overBudget
    }

    /** Copies the queue size and the drop count into [stats]. */
    internal fun refreshQueue() {
        val size = queue.size
        val dropped = queue.dropped
        mutableStats.update { it.copy(queued = size, dropped = dropped) }
    }
}
