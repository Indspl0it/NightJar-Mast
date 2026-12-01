package dev.nightjar.mast.detection.bus

import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.NormalizedEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Counters of the reorder step, for the health screen. Every value counts events since the bus
 * started.
 *
 * @property late Events delivered with the late flag.
 * @property releasedEarly Events released before their window ended, because a lane buffer was
 *   full. They stay in order.
 * @property clockAhead Late events whose time was more than one window ahead of the bus clock.
 * @property overflowLane Events that went to the shared overflow lane, because their SIM index was
 *   malformed or all lanes were in use.
 * @property discardedOnStop Events that waited in a lane when the bus stopped.
 */
public data class ReorderStats(
    public val late: Long,
    public val releasedEarly: Long,
    public val clockAhead: Long,
    public val overflowLane: Long,
    public val discardedOnStop: Long,
)

/**
 * The event bus of the app. It puts the events of each SIM in order and gives them to every
 * subscriber.
 *
 * Each SIM index has its own lane: an input channel, a [ReorderBuffer] and a coroutine on the
 * dispatcher that [laneDispatcher] returns for that lane. So the traffic of one SIM never waits
 * for the reorder window of another SIM. Events with SIM index -1 (device-wide) have their own
 * lane too.
 *
 * Producers:
 * - [publish] and [tryPublish] change no field of an event.
 * - A producer never blocks a thread. [publish] suspends only while the lane input is full;
 *   [tryPublish] never suspends.
 * - After the bus stopped, [publish] throws [IllegalStateException] and [tryPublish] returns
 *   false.
 *
 * Subscribers:
 * - Every subscriber has one bounded queue per lane and a [DeliveryPolicy]. It takes the queued
 *   event with the oldest release time over all lanes. A slow [DeliveryPolicy.DROP_OLDEST]
 *   subscriber loses its oldest events and never slows anyone. A slow
 *   [DeliveryPolicy.BLOCKING_SUSPEND] subscriber makes a lane wait only when that lane's own
 *   queue is full. Other lanes go on, so the backlog of one SIM never holds the events of another
 *   SIM, for this subscriber or for any other.
 * - A subscriber handler that throws, also with an error such as [NotImplementedError], is logged
 *   and restarted with its queues intact. Only a [VirtualMachineError] goes up to the scope.
 * - An event whose body type this app version does not know, and a generic event, reach every
 *   subscriber whose filter accepts all types, unchanged. A filter with a set of types never
 *   matches them (see [EventFilter]).
 * - A subscriber starts with the next event that a lane releases. Nothing is replayed.
 *
 * The bus stops when the job of [scope] completes. It then discards the events in the lanes and
 * counts them in [ReorderStats.discardedOnStop], closes every subscriber queue and ends every
 * subscriber flow. Producers resend from their last confirmed sequence number, as [EventBus]
 * says.
 *
 * @param scope The scope that runs the lanes and the handler subscribers. It must have a job.
 * @param config The window and the queue limits.
 * @param clock The elapsed real-time clock, the same clock as the event time.
 * @param laneDispatcher The dispatcher of each lane, one per SIM. The key is the SIM index, -1
 *   for device-wide events, or [OVERFLOW_LANE].
 * @param log Receives warnings about subscribers that fail or go over their budget.
 */
public class ReorderingEventBus(
    private val scope: CoroutineScope,
    private val config: BusConfig,
    private val clock: BusClock,
    private val laneDispatcher: (laneKey: Int) -> CoroutineDispatcher,
    private val log: BusLog,
) : EventBus {
    private val scopeJob: Job = requireNotNull(scope.coroutineContext[Job]) { "The bus scope must have a job" }

    /** Handler subscribers run under their own supervisor, so one that fails cannot stop the lanes. */
    private val handlerScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scopeJob))

    private val laneLock = Any()
    private val lanes = ConcurrentHashMap<Int, Lane>()
    private val subscriptions = CopyOnWriteArrayList<BusSubscription>()
    private val counters = ReorderCounters()
    private val overflowLaneCount = AtomicLong()
    private val discardedOnStopCount = AtomicLong()
    private val mutableStats = MutableStateFlow(BusStats.EMPTY.copy(reorderWindowMs = config.reorderWindowMs))

    @Volatile private var stopped = false

    init {
        scopeJob.invokeOnCompletion { stop() }
    }

    override val stats: StateFlow<BusStats> = mutableStats.asStateFlow()

    /** The current counters of the reorder step. */
    public fun reorderStats(): ReorderStats = ReorderStats(
        late = counters.late.get(),
        releasedEarly = counters.forced.get(),
        clockAhead = counters.clockAhead.get(),
        overflowLane = overflowLaneCount.get(),
        discardedOnStop = discardedOnStopCount.get(),
    )

    /** The subscribers that are active now. */
    public fun subscribers(): List<BusSubscription> = subscriptions.toList()

    /**
     * Publishes [events] in list order. Suspends while the input of a lane is full.
     *
     * @throws IllegalStateException when the bus stopped. The events before the failing one stay
     *   published.
     */
    override suspend fun publish(events: List<NormalizedEvent>) {
        if (events.isEmpty()) return
        for (event in events.toList()) {
            val lane = laneFor(event) ?: throw IllegalStateException("The event bus stopped")
            // A closed input throws ClosedSendChannelException, which is an IllegalStateException.
            lane.ingress.send(event)
        }
    }

    override fun tryPublish(event: NormalizedEvent): Boolean {
        val accepted = laneFor(event)?.ingress?.trySend(event)?.isSuccess == true
        if (!accepted) mutableStats.update { it.copy(dropped = it.dropped.saturatingInc()) }
        return accepted
    }

    /**
     * The events that match [filter], with a [DeliveryPolicy.BLOCKING_SUSPEND] queue of the
     * default size, so no event is lost. The late flag is not visible here; use [envelopes] for it.
     */
    override fun events(filter: EventFilter): Flow<NormalizedEvent> = envelopes(filter).map { it.event }

    /**
     * The events that match [filter], with their late flag. Each collection registers its own
     * subscriber when it starts and removes it when it ends. The flow completes when the bus
     * stops. An exception in the collector ends the collection; it does not affect other
     * subscribers.
     *
     * @param policy How the queue acts when the collector is slow.
     * @param capacity The size of the queue for each lane.
     * @param name The subscriber name for logs and the health screen.
     */
    public fun envelopes(
        filter: EventFilter = EventFilter.ALL,
        policy: DeliveryPolicy = DeliveryPolicy.BLOCKING_SUSPEND,
        capacity: Int = config.queueCapacity,
        name: String = "flow",
    ): Flow<BusEnvelope> {
        validate(name, capacity)
        return flow {
            val subscription = register(name, filter, policy, capacity)
            try {
                while (true) {
                    val delivery = subscription.queue.take() ?: break
                    refreshLag(clock.nowNs())
                    emit(delivery.envelope)
                    subscription.onDelivered()
                }
            } finally {
                unregister(subscription)
            }
        }
    }

    /**
     * Registers a subscriber whose [handler] the bus runs in its own coroutine.
     *
     * When [handler] throws, the bus logs the failure, counts it, and goes on with the next queued
     * event: the handler restarts with its queue intact. Other subscribers do not notice.
     *
     * When [budgetMs] is set, a handler call that takes longer is counted in
     * [SubscriptionStats.overBudget] and logged. A call that suspends past the budget is
     * cancelled. A call that blocks its thread cannot be cancelled; it is counted when it returns.
     *
     * @param name The subscriber name for logs and the health screen. Not blank.
     * @param budgetMs The time budget of one handler call in milliseconds, 1 or more, or null for
     *   no budget.
     * @param context Extra context for the handler coroutine, for example a dispatcher.
     */
    public fun subscribe(
        name: String,
        filter: EventFilter = EventFilter.ALL,
        policy: DeliveryPolicy = DeliveryPolicy.BLOCKING_SUSPEND,
        capacity: Int = config.queueCapacity,
        budgetMs: Long? = null,
        context: CoroutineContext = EmptyCoroutineContext,
        handler: suspend (BusEnvelope) -> Unit,
    ): BusSubscription {
        validate(name, capacity)
        require(budgetMs == null || budgetMs >= 1) { "The time budget must be 1 ms or more: $budgetMs" }
        // A job in the context would detach the handler from the bus supervisor and its stop.
        require(context[Job] == null) { "The handler context must not contain a job" }
        val subscription = register(name, filter, policy, capacity)
        val job = handlerScope.launch(context) { runHandler(subscription, budgetMs, handler) }
        // Also when the scope was already cancelled and the body never ran.
        job.invokeOnCompletion { unregister(subscription) }
        subscription.job = job
        return subscription
    }

    private suspend fun runHandler(
        subscription: BusSubscription,
        budgetMs: Long?,
        handler: suspend (BusEnvelope) -> Unit,
    ) {
        while (true) {
            val delivery = subscription.queue.take() ?: return
            refreshLag(clock.nowNs())
            handleOne(subscription, delivery.envelope, budgetMs, handler)
        }
    }

    private suspend fun handleOne(
        subscription: BusSubscription,
        envelope: BusEnvelope,
        budgetMs: Long?,
        handler: suspend (BusEnvelope) -> Unit,
    ) {
        val startNs = clock.nowNs()
        try {
            val finished = if (budgetMs == null) {
                handler(envelope)
                true
            } else {
                withTimeoutOrNull(budgetMs) {
                    handler(envelope)
                    true
                } ?: false
            }
            val tookNs = saturatingSub(clock.nowNs(), startNs)
            val budgetNs = budgetMs?.let { it * BusConfig.NANOS_PER_MILLI }
            if (!finished || (budgetNs != null && tookNs > budgetNs)) {
                val count = subscription.onOverBudget()
                if (shouldLog(count)) {
                    val text = "Subscriber ${subscription.name} went over its budget of $budgetMs ms ($count times)"
                    log.warn(text, null)
                }
            }
            if (finished) subscription.onDelivered()
        } catch (e: CancellationException) {
            // Our own cancellation ends the handler. A cancellation exception that the handler
            // threw while this coroutine is still active is a handler failure.
            currentCoroutineContext().ensureActive()
            onHandlerFailure(subscription, e)
        } catch (e: VirtualMachineError) {
            // Out of memory or a broken runtime: the process cannot go on safely.
            throw e
        } catch (e: Throwable) {
            // Also errors such as NotImplementedError or AssertionError: the handler is broken for
            // this event, not the bus.
            onHandlerFailure(subscription, e)
        }
    }

    private fun onHandlerFailure(subscription: BusSubscription, error: Throwable) {
        val count = subscription.onFailure()
        if (shouldLog(count)) {
            log.warn("Subscriber ${subscription.name} failed and restarts with its queue ($count failures)", error)
        }
    }

    private fun validate(name: String, capacity: Int) {
        require(name.isNotBlank()) { "A subscriber needs a name" }
        require(capacity in 1..BusConfig.MAX_CAPACITY) {
            "The queue size must be from 1 to ${BusConfig.MAX_CAPACITY}: $capacity"
        }
    }

    private fun register(name: String, filter: EventFilter, policy: DeliveryPolicy, capacity: Int): BusSubscription {
        val subscription = BusSubscription(name, filter, policy, capacity)
        subscriptions.add(subscription)
        // stop() may have run between the check and the add; close here so nothing waits forever.
        if (stopped) unregister(subscription)
        return subscription
    }

    private fun unregister(subscription: BusSubscription) {
        subscription.close()
        subscriptions.remove(subscription)
        refreshLag(clock.nowNs())
    }

    /** The lane for the SIM of [event], created on first use, or null when the bus stopped. */
    private fun laneFor(event: NormalizedEvent): Lane? {
        if (stopped) return null
        val wanted = if (event.sim < DEVICE_SIM) OVERFLOW_LANE else event.sim
        val lane = lanes[wanted] ?: synchronized(laneLock) {
            if (stopped) return null
            lanes[wanted] ?: run {
                val key = if (wanted == OVERFLOW_LANE || lanes.size >= config.maxLanes) OVERFLOW_LANE else wanted
                lanes[key] ?: Lane(key).also { created ->
                    lanes[key] = created
                    created.start()
                }
            }
        }
        // Every event routed to the shared overflow lane counts, also when that lane already exists:
        // a malformed SIM index finds the overflow lane on the fast path above.
        if (lane.key == OVERFLOW_LANE) overflowLaneCount.incrementAndGet()
        return lane
    }

    private fun stop() {
        synchronized(laneLock) { stopped = true }
        // The lane coroutines are children of the scope, so they stop too and close their inputs.
        for (subscription in subscriptions.toList()) unregister(subscription)
    }

    /** Hands [released] to every matching subscriber, in order. */
    private suspend fun fanOut(laneKey: Int, released: List<BusEnvelope>, nowNs: Long) {
        if (released.isEmpty()) return
        for (envelope in released) {
            for (subscription in subscriptions) {
                if (!subscription.filter.matches(envelope.event)) continue
                // The lane waits only for its own queue in the subscriber, never for other lanes.
                if (subscription.queue.put(laneKey, Delivery(envelope, nowNs))) subscription.refreshQueue()
            }
        }
        refreshLag(nowNs)
    }

    /** Sets [BusStats.lagMs] to the wait of the oldest queued event over all subscribers. */
    private fun refreshLag(nowNs: Long) {
        var worstNs = 0L
        for (subscription in subscriptions) {
            val oldest = subscription.queue.oldestReleasedNs() ?: continue
            worstNs = maxOf(worstNs, saturatingSub(nowNs, oldest))
        }
        val lagMs = worstNs / BusConfig.NANOS_PER_MILLI
        mutableStats.update { if (it.lagMs == lagMs) it else it.copy(lagMs = lagMs) }
    }

    private inner class Lane(val key: Int) {
        val ingress = Channel<NormalizedEvent>(config.ingressCapacity)
        private val buffer = ReorderBuffer(config.reorderWindowNs, config.reorderMaxEvents, counters)

        fun start() {
            val job = scope.launch(laneDispatcher(key)) { run() }
            job.invokeOnCompletion { onStopped() }
        }

        private suspend fun run() {
            while (true) {
                val nowNs = clock.nowNs()
                val dueNs = buffer.nextDueNs()
                if (dueNs != null && dueNs <= nowNs) {
                    fanOut(key, buffer.releaseDue(nowNs), nowNs)
                    continue
                }
                val next = receive(dueNs, nowNs) ?: continue
                val event = next.getOrNull() ?: return
                mutableStats.update { it.copy(published = it.published.saturatingInc()) }
                val arrivedNs = clock.nowNs()
                fanOut(key, buffer.offer(event, arrivedNs), arrivedNs)
            }
        }

        /** The next input, or null when [dueNs] comes first. Select keeps a received event safe. */
        @OptIn(ExperimentalCoroutinesApi::class)
        private suspend fun receive(dueNs: Long?, nowNs: Long): ChannelResult<NormalizedEvent>? {
            if (dueNs == null) return ingress.receiveCatching()
            val waitMs = ceilMillis(saturatingSub(dueNs, nowNs))
            return select {
                ingress.onReceiveCatching { it }
                onTimeout(waitMs) { null }
            }
        }

        /** Runs once the lane coroutine ends. Counts what the lane still held. */
        private fun onStopped() {
            ingress.close()
            var discarded = buffer.size.toLong()
            while (ingress.tryReceive().isSuccess) discarded++
            discardedOnStopCount.addAndGet(discarded)
        }
    }

    public companion object {
        /** The lane key of the shared overflow lane. */
        public const val OVERFLOW_LANE: Int = Int.MIN_VALUE

        private const val DEVICE_SIM: Int = -1

        /** Log the first failures, then one in every thousand, so a broken handler cannot flood the log. */
        private const val LOG_FIRST: Long = 10L
        private const val LOG_EVERY: Long = 1000L

        private fun shouldLog(count: Long): Boolean = count <= LOG_FIRST || count % LOG_EVERY == 0L

        private fun ceilMillis(ns: Long): Long {
            if (ns <= 0L) return 1L
            val whole = ns / BusConfig.NANOS_PER_MILLI
            return if (ns % BusConfig.NANOS_PER_MILLI == 0L) whole else whole + 1
        }
    }
}
