package dev.nightjar.mast.core.api.event

import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent

/**
 * Selects the events that a bus subscriber receives.
 *
 * An event matches when all three conditions are true:
 * - [types] is null, or it contains the body type of the event.
 * - [sims] is null, or it contains the SIM slot of the event.
 * - The confidence of the event is [minConfidence] or higher.
 *
 * Null means "all". An empty set means "none": a filter with an empty set matches no event.
 * Confidence order is high, medium, low. An event or a minimum with unknown confidence counts as
 * low, so the default filter receives every event.
 *
 * @property types The body types to receive, or null for all types.
 * @property sims The SIM slots to receive, or null for all slots. [SimSlot.DEVICE] selects
 *   device-wide events.
 * @property minConfidence The lowest confidence to receive.
 * @since apiLevel 1
 */
public data class EventFilter(
    public val types: Set<EventType>? = null,
    public val sims: Set<SimSlot>? = null,
    public val minConfidence: Confidence = Confidence.CONFIDENCE_LOW,
) {
    /**
     * True when [event] matches this filter.
     *
     * An event without a body matches only when [types] is null. An event with a SIM index lower
     * than -1 is malformed. It matches only when [sims] is null.
     *
     * @since apiLevel 1
     */
    public fun matches(event: NormalizedEvent): Boolean =
        matchesType(event) && matchesSim(event) && rank(event.confidence) >= rank(minConfidence)

    private fun matchesType(event: NormalizedEvent): Boolean {
        val wanted = types ?: return true
        val type = EventType.of(event) ?: return false
        return type in wanted
    }

    private fun matchesSim(event: NormalizedEvent): Boolean {
        val wanted = sims ?: return true
        if (event.sim < SimSlot.DEVICE.index) return false
        return SimSlot(event.sim) in wanted
    }

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The filter that matches every event.
         *
         * @since apiLevel 1
         */
        public val ALL: EventFilter = EventFilter()

        private fun rank(confidence: Confidence): Int = when (confidence) {
            Confidence.CONFIDENCE_HIGH -> 3
            Confidence.CONFIDENCE_MEDIUM -> 2
            Confidence.CONFIDENCE_LOW, Confidence.CONFIDENCE_UNSPECIFIED -> 1
        }
    }
}
