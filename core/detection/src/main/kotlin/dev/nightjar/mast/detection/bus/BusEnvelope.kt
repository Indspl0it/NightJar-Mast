package dev.nightjar.mast.detection.bus

import nightjar.contract.v1.NormalizedEvent

/**
 * One event as the bus delivers it.
 *
 * @property event The event, with the emergency context flag that the bus set when it accepted
 *   the event. The bus changes no other field.
 * @property late True when the bus could not put the event in order. That is the case when the
 *   event was older than the reorder window when it arrived, when an event that sorts after it
 *   was already delivered, or when its time was more than one window ahead of the bus clock. A
 *   late event is delivered at once. It is never dropped.
 */
public data class BusEnvelope(
    public val event: NormalizedEvent,
    public val late: Boolean,
)

/** How a subscriber queue acts when it is full. */
public enum class DeliveryPolicy {
    /**
     * The SIM lane waits until the queue has space. Use it for the recorder, the store and the
     * analyzer runtime, which must see every event. The producer does not wait: events collect in
     * the lane input and then in the bridge ring.
     */
    BLOCKING_SUSPEND,

    /**
     * The queue removes its oldest event and counts it as dropped. Use it for the user interface
     * and the console, which only need recent events.
     */
    DROP_OLDEST,
}

/** The elapsed real-time clock of the bus, in nanoseconds since boot. */
public fun interface BusClock {
    /** The current time in nanoseconds. */
    public fun nowNs(): Long
}

/**
 * The log of the bus. Messages name subscribers and counts, never identifiers from events.
 */
public fun interface BusLog {
    /** Writes a warning, with the exception that caused it when there is one. */
    public fun warn(message: String, error: Throwable?)
}
