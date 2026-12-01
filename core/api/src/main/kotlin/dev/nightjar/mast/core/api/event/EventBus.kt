package dev.nightjar.mast.core.api.event

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import nightjar.contract.v1.NormalizedEvent

/**
 * The in-process bus that carries normalized events from the sources to the analyzers, the
 * recorder, the store and the user interface.
 *
 * The bus keeps the order of events per SIM. There is one bus in the app; it is not a plug-in.
 *
 * @since apiLevel 1
 */
public interface EventBus {
    /**
     * Publishes [events] in list order. Subscribers see them in the same order. Suspends while the
     * buffer is full (backpressure). An empty list does nothing.
     *
     * When the caller is cancelled during the call, a prefix of [events] may already be published.
     * The rest is not published. Producers resend from their last confirmed sequence number.
     *
     * @since apiLevel 1
     */
    public suspend fun publish(events: List<NormalizedEvent>)

    /**
     * Publishes [event] without suspending.
     *
     * @return false when the buffer is full. The bus then counts the event in [BusStats.dropped].
     * @since apiLevel 1
     */
    public fun tryPublish(event: NormalizedEvent): Boolean

    /**
     * The events that match [filter], in order per SIM. The flow starts with the next published
     * event; it does not replay older events.
     *
     * @since apiLevel 1
     */
    public fun events(filter: EventFilter = EventFilter.ALL): Flow<NormalizedEvent>

    /**
     * The current counters of the bus.
     *
     * @since apiLevel 1
     */
    public val stats: StateFlow<BusStats>
}
