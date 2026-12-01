package dev.nightjar.mast.app.wiring.detection

import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onEach
import nightjar.contract.v1.NormalizedEvent

/**
 * The analyzer view of the bus, as the scheduler reads it, that also hands each event to the event
 * history of the gate functions ([observe]) before the scheduler routes it.
 *
 * The scheduler is the only reader, so each event goes into the history once, in bus order, and
 * before any analyzer step for it. An analyzer step can run after later events were added; the
 * history never counts an event later than the checked one, and never the checked one itself.
 * A failure of [observe] never stops the event: the history then misses it.
 */
internal class HistoryFeedingBus(
    private val bus: EventBus,
    private val observe: (NormalizedEvent) -> Unit,
) : EventBus {

    override suspend fun publish(events: List<NormalizedEvent>) = bus.publish(events)

    override fun tryPublish(event: NormalizedEvent): Boolean = bus.tryPublish(event)

    override fun events(filter: EventFilter): Flow<NormalizedEvent> = bus.events(filter).onEach { event ->
        try {
            observe(event)
        } catch (_: RuntimeException) {
            // The history misses this event; a later count over its window may undercount, which
            // the history cannot see. Keep the event flowing to the analyzers.
        }
    }

    override val stats: StateFlow<BusStats>
        get() = bus.stats
}
