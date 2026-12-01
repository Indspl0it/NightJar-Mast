package dev.nightjar.mast.core.api.event

/**
 * Counters of the event bus, for the health screen and the pipeline-health event.
 *
 * @property published The number of events that the bus accepted since it started.
 * @property dropped The number of events that the bus refused because its buffer was full.
 * @property reorderWindowMs How long the bus holds events to put them in order per SIM, in
 *   milliseconds.
 * @property lagMs How far the slowest subscriber is behind the newest event, in milliseconds.
 * @since apiLevel 1
 */
public data class BusStats(
    public val published: Long,
    public val dropped: Long,
    public val reorderWindowMs: Long,
    public val lagMs: Long,
) {
    init {
        require(published >= 0) { "The published count cannot be negative: $published" }
        require(dropped >= 0) { "The dropped count cannot be negative: $dropped" }
        require(reorderWindowMs >= 0) { "The reorder window cannot be negative: $reorderWindowMs" }
        require(lagMs >= 0) { "The lag cannot be negative: $lagMs" }
    }

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The counters of a bus that has not received an event.
         *
         * @since apiLevel 1
         */
        public val EMPTY: BusStats = BusStats(published = 0, dropped = 0, reorderWindowMs = 0, lagMs = 0)
    }
}
