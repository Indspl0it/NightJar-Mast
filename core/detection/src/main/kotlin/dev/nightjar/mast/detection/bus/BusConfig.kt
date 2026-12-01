package dev.nightjar.mast.detection.bus

/**
 * Limits of the event bus. Every queue and buffer of the bus has a fixed upper size.
 *
 * @property reorderWindowMs How long the bus holds an event to put it in order per SIM, in
 *   milliseconds. 0 turns reordering off: events go out in arrival order, and only an event that
 *   would break the order is marked late.
 * @property reorderMaxEvents The most events that one SIM lane holds for reordering. When a lane
 *   holds more, the bus releases the earliest event before its window ends and counts it.
 * @property ingressCapacity The most events that wait for one SIM lane before the lane reads them.
 *   When this is full, [ReorderingEventBus.publish] suspends and [ReorderingEventBus.tryPublish]
 *   refuses the event.
 * @property queueCapacity The default size of the queue that one subscriber has for each lane.
 * @property maxLanes The most SIM lanes, the device-wide lane included. Events for further SIM
 *   indexes share one overflow lane.
 */
public data class BusConfig(
    public val reorderWindowMs: Long = DEFAULT_REORDER_WINDOW_MS,
    public val reorderMaxEvents: Int = DEFAULT_CAPACITY,
    public val ingressCapacity: Int = DEFAULT_CAPACITY,
    public val queueCapacity: Int = DEFAULT_CAPACITY,
    public val maxLanes: Int = DEFAULT_MAX_LANES,
) {
    init {
        require(reorderWindowMs in 0..MAX_REORDER_WINDOW_MS) {
            "The reorder window must be from 0 to $MAX_REORDER_WINDOW_MS ms: $reorderWindowMs"
        }
        require(reorderMaxEvents in 1..MAX_CAPACITY) {
            "The reorder buffer size must be from 1 to $MAX_CAPACITY: $reorderMaxEvents"
        }
        require(ingressCapacity in 1..MAX_CAPACITY) {
            "The lane input size must be from 1 to $MAX_CAPACITY: $ingressCapacity"
        }
        require(queueCapacity in 1..MAX_CAPACITY) {
            "The subscriber queue size must be from 1 to $MAX_CAPACITY: $queueCapacity"
        }
        require(maxLanes in 1..MAX_LANES) { "The lane count must be from 1 to $MAX_LANES: $maxLanes" }
    }

    /** The reorder window in nanoseconds. */
    internal val reorderWindowNs: Long
        get() = reorderWindowMs * NANOS_PER_MILLI

    public companion object {
        /** The default reorder window: none. Events go out in arrival order at once. */
        public const val DEFAULT_REORDER_WINDOW_MS: Long = 0L

        /** The default size of every bounded buffer and queue. */
        public const val DEFAULT_CAPACITY: Int = 4096

        /** The default number of SIM lanes: device-wide, two SIM slots and spare slots. */
        public const val DEFAULT_MAX_LANES: Int = 8

        /** The longest reorder window. A longer window would hold events too long for alerts. */
        public const val MAX_REORDER_WINDOW_MS: Long = 10_000L

        /** The largest size of one buffer or queue. */
        public const val MAX_CAPACITY: Int = 1_000_000

        /** The largest lane count. */
        public const val MAX_LANES: Int = 64

        internal const val NANOS_PER_MILLI: Long = 1_000_000L
    }
}
