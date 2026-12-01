package dev.nightjar.mast.core.api.fakes.plugin

import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nightjar.contract.v1.NormalizedEvent

/**
 * An in-memory [EventBus] that keeps the publish order and records every accepted batch.
 *
 * Behaviour, the same as the real bus:
 * - Events reach the subscribers in publish order, so the order per SIM is kept.
 * - A subscriber receives only the events published after it subscribed. Nothing is replayed.
 *   With no subscriber, accepted events are counted and recorded, but nobody receives them.
 * - The bus changes no field of an event.
 * - The buffer holds [capacity] events for the slowest subscriber. When it is full, [publish]
 *   suspends and [tryPublish] returns false and counts the event in [BusStats.dropped].
 * - [publish] of an empty list does nothing. When the caller of [publish] is cancelled, the events
 *   accepted before the cancellation stay published and recorded. The rest are not published.
 *
 * Test levers:
 * - [bufferFull] makes the buffer act as full without a slow subscriber, so a test can check
 *   backpressure in a deterministic way.
 * - [publishedBatches] and [publishedEvents] hold the accepted events.
 *   [publishedEvents] has the same order as the events that a subscriber receives, also when
 *   [publish] and [tryPublish] run at the same time.
 * - [callLog] records every call with its arguments as the caller passed them.
 *
 * @param capacity The number of events that the buffer holds for a slow subscriber. 1 or more.
 * @param reorderWindowMs The value that [stats] reports as the reorder window. 0 or more.
 */
public class FakeEventBus(
    public val capacity: Int = DEFAULT_CAPACITY,
    reorderWindowMs: Long = 0L,
) : EventBus {
    init {
        require(capacity >= 1) { "The buffer capacity must be 1 or more: $capacity" }
        require(reorderWindowMs >= 0) { "The reorder window cannot be negative: $reorderWindowMs" }
    }

    private val shared = MutableSharedFlow<NormalizedEvent>(
        replay = 0,
        extraBufferCapacity = capacity,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    private val publishMutex = Mutex()
    private val lock = Any()
    private val batches = mutableListOf<List<NormalizedEvent>>()
    private val accepted = mutableListOf<NormalizedEvent>()
    private val fullGate = MutableStateFlow(false)

    /** True while a [publish] call waits in the flow for buffer space. Guarded by [lock]. */
    private var waitingEmit: Boolean = false
    private val mutableStats = MutableStateFlow(BusStats.EMPTY.copy(reorderWindowMs = reorderWindowMs))

    /** The calls on this fake, with the arguments as the caller passed them. */
    public val callLog: PluginCallLog = PluginCallLog()

    /**
     * True makes the buffer act as full: [publish] suspends until the value is false again, and
     * [tryPublish] returns false.
     */
    public var bufferFull: Boolean
        get() = fullGate.value
        set(value) {
            fullGate.value = value
        }

    /**
     * The accepted events per call: one entry per [publish] call that accepted at least one event,
     * and one entry with one event per accepted [tryPublish]. Entries are in the order the calls
     * completed. The events carry the flag that the bus set.
     */
    public val publishedBatches: List<List<NormalizedEvent>>
        get() = synchronized(lock) { batches.toList() }

    /** Every accepted event in the order the bus accepted it, with the flag that the bus set. */
    public val publishedEvents: List<NormalizedEvent>
        get() = synchronized(lock) { accepted.toList() }

    /** The number of active subscribers. A test can wait for a value before it publishes. */
    public val subscriptionCount: StateFlow<Int>
        get() = shared.subscriptionCount

    /**
     * The counters of the bus. The fake has no reorder buffer and no clock, so [BusStats.lagMs] is
     * always 0 and [BusStats.reorderWindowMs] is the value from the constructor.
     */
    override val stats: StateFlow<BusStats> = mutableStats.asStateFlow()

    override suspend fun publish(events: List<NormalizedEvent>) {
        val batch = events.toList()
        callLog.record("publish", batch)
        if (batch.isEmpty()) return
        publishMutex.withLock {
            val done = ArrayList<NormalizedEvent>(batch.size)
            try {
                for (event in batch) {
                    fullGate.first { full -> !full }
                    done.add(publishOne(event))
                }
            } finally {
                // Also on cancellation: the accepted prefix stays recorded.
                if (done.isNotEmpty()) synchronized(lock) { batches.add(done.toList()) }
            }
        }
    }

    /**
     * Publishes one event and returns it.
     *
     * The fast path emits and records under [lock], the same as [tryPublish]. When the buffer is
     * full, the event waits in [MutableSharedFlow.emit] with [waitingEmit] set. While it waits,
     * [tryPublish] refuses events (the buffer is full, and an accepted event would pass the waiting
     * one) and other [publish] calls wait for [publishMutex]. So no other event reaches the flow
     * between the emit and the record, and [publishedEvents] has the order that subscribers see.
     */
    private suspend fun publishOne(stamped: NormalizedEvent): NormalizedEvent {
        val fast = synchronized(lock) {
            shared.tryEmit(stamped).also { emitted ->
                if (emitted) accepted.add(stamped) else waitingEmit = true
            }
        }
        if (!fast) {
            try {
                shared.emit(stamped)
                synchronized(lock) { accepted.add(stamped) }
            } finally {
                synchronized(lock) { waitingEmit = false }
            }
        }
        mutableStats.update { it.copy(published = it.published.saturatingInc()) }
        return stamped
    }

    override fun tryPublish(event: NormalizedEvent): Boolean {
        callLog.record("tryPublish", event)
        val stamped = event
        val ok = !fullGate.value && synchronized(lock) {
            !waitingEmit && shared.tryEmit(stamped).also { emitted ->
                if (emitted) {
                    accepted.add(stamped)
                    batches.add(listOf(stamped))
                }
            }
        }
        mutableStats.update {
            if (ok) it.copy(published = it.published.saturatingInc()) else it.copy(dropped = it.dropped.saturatingInc())
        }
        return ok
    }

    override fun events(filter: EventFilter): Flow<NormalizedEvent> {
        callLog.record("events", filter)
        return shared.filter { filter.matches(it) }
    }

    /** Removes the recorded batches, events and calls. The counters in [stats] stay. */
    public fun clearRecords() {
        synchronized(lock) {
            batches.clear()
            accepted.clear()
        }
        callLog.clear()
    }

    /** Defaults of the fake bus. */
    public companion object {
        /** The default buffer capacity. */
        public const val DEFAULT_CAPACITY: Int = 64
    }
}
