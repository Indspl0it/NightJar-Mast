package dev.nightjar.mast.core.api.analyzer.descriptor

import dev.nightjar.mast.core.api.event.EventType

/**
 * The names that analyzer descriptors use for event types in `consumes` and in transition `on`.
 *
 * A name is the contract message name of the event body, for example `IdentityRequested` for
 * [EventType.IDENTITY_REQUESTED]. It is the [EventType] name in Pascal case, except that the
 * generic body message is `GenericEvent`.
 *
 * @since apiLevel 1
 */
public object EventTypeNames {
    // The only body message whose name is not the Pascal case of its event type.
    private val EXCEPTIONS: Map<EventType, String> = mapOf(EventType.GENERIC to "GenericEvent")

    private val BY_NAME: Map<String, EventType> = EventType.entries.associateBy { nameOf(it) }

    /**
     * Every valid name, in [EventType] order.
     *
     * @since apiLevel 1
     */
    public val ALL: List<String> = EventType.entries.map { nameOf(it) }

    /**
     * Returns the descriptor name of [type].
     *
     * @since apiLevel 1
     */
    public fun nameOf(type: EventType): String =
        EXCEPTIONS[type] ?: type.name.split('_').joinToString(separator = "") { part ->
            part.take(1) + part.drop(1).lowercase()
        }

    /**
     * Returns the event type with the descriptor [name], or null when no event type has it.
     * The match is exact and case-sensitive.
     *
     * @since apiLevel 1
     */
    public fun typeOf(name: String): EventType? = BY_NAME[name]
}
