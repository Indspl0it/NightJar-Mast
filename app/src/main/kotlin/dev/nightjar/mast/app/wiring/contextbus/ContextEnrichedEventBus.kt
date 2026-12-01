package dev.nightjar.mast.app.wiring.contextbus

import dev.nightjar.mast.context.enrich.ContextEnrichmentStage
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.detection.bus.DeliveryPolicy
import dev.nightjar.mast.detection.bus.ReorderingEventBus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.NormalizedEvent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The event bus as the analyzers see it: every event goes through the context stage first.
 *
 * One subscriber of the [bus], named [SUBSCRIBER_NAME], takes every event in order and calls
 * [ContextEnrichmentStage.process] once for it. The stage fills the protection fields from the
 * security state of the SIM and applies the event to the context records. The enriched event then
 * goes to every collector of [events]. So the analyzers read the context that their event left,
 * and the records follow the events also when no analyzer collects.
 *
 * - Producers publish through this view or through [bus]: [publish] and [tryPublish] go to [bus].
 * - The context stage waits for [start]'s restore step, at most [restoreTimeoutMs], before the
 *   first event. Events that arrive in that time wait in the bounded queue of the subscriber.
 * - When the stage throws, the event goes on without enrichment, which reads as unknown, and the
 *   failure is counted in [stageFailures].
 * - A collector of [events] that is slow makes the context subscriber wait. The subscriber queue
 *   of [bus] is bounded, so then the lanes of [bus] wait as for any blocking subscriber.
 *
 * @param bus the bus that orders the events of each SIM.
 * @param stage the context stage.
 * @param bufferCapacity the events that may wait for a slow collector before the stage waits.
 * @param restoreTimeoutMs the longest wait for the restore step before the first event.
 */
class ContextEnrichedEventBus(
    private val bus: ReorderingEventBus,
    private val stage: ContextEnrichmentStage,
    bufferCapacity: Int = DEFAULT_BUFFER_CAPACITY,
    private val restoreTimeoutMs: Long = DEFAULT_RESTORE_TIMEOUT_MS,
) : EventBus {

    init {
        require(bufferCapacity in 1..MAX_BUFFER_CAPACITY) { "The buffer must hold 1 to $MAX_BUFFER_CAPACITY events" }
        require(restoreTimeoutMs >= 0L) { "The restore timeout must not be negative" }
    }

    private val started = AtomicBoolean(false)
    private val failures = AtomicLong()
    private val enriched = MutableSharedFlow<NormalizedEvent>(
        replay = 0,
        extraBufferCapacity = bufferCapacity,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )

    /** Events that the stage could not process. They went on without enrichment. */
    val stageFailures: Long get() = failures.get()

    override val stats: StateFlow<BusStats> get() = bus.stats

    /**
     * Starts the context subscriber. [beforeFirstEvent] runs once in [scope] before the stage
     * takes the first event, for example to restore the context records. A failure or timeout of
     * it does not stop the stage: the records then start empty. Returns false when it was already
     * started.
     */
    fun start(scope: CoroutineScope, beforeFirstEvent: suspend () -> Unit): Boolean {
        if (!started.compareAndSet(false, true)) return false
        val ready = CompletableDeferred<Unit>()
        scope.launch {
            try {
                withTimeoutOrNull(restoreTimeoutMs) { beforeFirstEvent() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The records start empty, which reads as unknown.
            } finally {
                ready.complete(Unit)
            }
        }
        bus.subscribe(name = SUBSCRIBER_NAME, filter = EventFilter.ALL, policy = DeliveryPolicy.BLOCKING_SUSPEND) {
            ready.await()
            enriched.emit(process(it.event))
        }
        return true
    }

    private fun process(event: NormalizedEvent): NormalizedEvent = try {
        stage.process(event)
    } catch (_: Exception) {
        failures.incrementAndGet()
        event
    }

    override suspend fun publish(events: List<NormalizedEvent>) {
        bus.publish(events)
    }

    override fun tryPublish(event: NormalizedEvent): Boolean = bus.tryPublish(event)

    /**
     * The enriched events that match [filter], from the next event on. Nothing is replayed. The
     * flow ends when the collector stops.
     */
    override fun events(filter: EventFilter): Flow<NormalizedEvent> =
        if (filter == EventFilter.ALL) enriched else enriched.filter { filter.matches(it) }

    companion object {
        /** The name of the context subscriber on the bus. */
        const val SUBSCRIBER_NAME: String = "context-stage"

        const val DEFAULT_BUFFER_CAPACITY: Int = 1024
        const val MAX_BUFFER_CAPACITY: Int = 65_536
        const val DEFAULT_RESTORE_TIMEOUT_MS: Long = 2_000L
    }
}
