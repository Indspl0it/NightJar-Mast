package dev.nightjar.mast.core.api.event

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import kotlin.test.assertFailsWith

class EventFilterTest {

    private fun cellEvent(sim: Int = 0, confidence: Confidence = Confidence.CONFIDENCE_HIGH) =
        NormalizedEvent(seq = 1L, sim = sim, confidence = confidence, cell_observed = CellObserved())

    private fun netTypeEvent(sim: Int = 0) =
        NormalizedEvent(seq = 2L, sim = sim, confidence = Confidence.CONFIDENCE_HIGH, net_type_changed = NetTypeChanged())

    private val noBodyEvent = NormalizedEvent(seq = 3L, sim = 0, confidence = Confidence.CONFIDENCE_HIGH)

    @Test
    fun allMatchesEveryEventIncludingMalformedOnes() {
        val events = listOf(
            cellEvent(),
            netTypeEvent(sim = 1),
            cellEvent(sim = -1),
            cellEvent(sim = -5),
            cellEvent(confidence = Confidence.CONFIDENCE_LOW),
            cellEvent(confidence = Confidence.CONFIDENCE_UNSPECIFIED),
            noBodyEvent,
        )

        assertThat(events.all { EventFilter.ALL.matches(it) }).isTrue()
        assertThat(EventFilter.ALL).isEqualTo(EventFilter())
    }

    @Test
    fun typeFilterKeepsOnlyListedTypes() {
        val filter = EventFilter(types = setOf(EventType.CELL_OBSERVED))

        assertThat(filter.matches(cellEvent())).isTrue()
        assertThat(filter.matches(netTypeEvent())).isFalse()
        assertThat(filter.matches(noBodyEvent)).isFalse()
    }

    @Test
    fun emptySetsMatchNothing() {
        assertThat(EventFilter(types = emptySet()).matches(cellEvent())).isFalse()
        assertThat(EventFilter(sims = emptySet()).matches(cellEvent())).isFalse()
    }

    @Test
    fun simFilterKeepsOnlyListedSlotsAndDeviceWideOnlyWhenListed() {
        val firstSim = EventFilter(sims = setOf(SimSlot(0)))
        val device = EventFilter(sims = setOf(SimSlot.DEVICE))

        assertThat(firstSim.matches(cellEvent(sim = 0))).isTrue()
        assertThat(firstSim.matches(cellEvent(sim = 1))).isFalse()
        assertThat(firstSim.matches(cellEvent(sim = -1))).isFalse()
        assertThat(device.matches(cellEvent(sim = -1))).isTrue()
        assertThat(device.matches(cellEvent(sim = 0))).isFalse()
    }

    @Test
    fun malformedSimIndexMatchesNoSimSetAndDoesNotThrow() {
        val filter = EventFilter(sims = setOf(SimSlot.DEVICE, SimSlot(0)))

        assertThat(filter.matches(cellEvent(sim = -2))).isFalse()
        assertThat(filter.matches(cellEvent(sim = Int.MIN_VALUE))).isFalse()
    }

    @Test
    fun minConfidenceKeepsEventsAtOrAboveTheMinimum() {
        val medium = EventFilter(minConfidence = Confidence.CONFIDENCE_MEDIUM)
        val high = EventFilter(minConfidence = Confidence.CONFIDENCE_HIGH)

        assertThat(medium.matches(cellEvent(confidence = Confidence.CONFIDENCE_HIGH))).isTrue()
        assertThat(medium.matches(cellEvent(confidence = Confidence.CONFIDENCE_MEDIUM))).isTrue()
        assertThat(medium.matches(cellEvent(confidence = Confidence.CONFIDENCE_LOW))).isFalse()
        assertThat(medium.matches(cellEvent(confidence = Confidence.CONFIDENCE_UNSPECIFIED))).isFalse()
        assertThat(high.matches(cellEvent(confidence = Confidence.CONFIDENCE_MEDIUM))).isFalse()
    }

    @Test
    fun unknownMinimumConfidenceCountsAsLow() {
        val filter = EventFilter(minConfidence = Confidence.CONFIDENCE_UNSPECIFIED)

        assertThat(filter.matches(cellEvent(confidence = Confidence.CONFIDENCE_LOW))).isTrue()
        assertThat(filter.matches(cellEvent(confidence = Confidence.CONFIDENCE_UNSPECIFIED))).isTrue()
    }

    @Test
    fun allConditionsMustHold() {
        val filter = EventFilter(
            types = setOf(EventType.CELL_OBSERVED),
            sims = setOf(SimSlot(1)),
            minConfidence = Confidence.CONFIDENCE_MEDIUM,
        )

        assertThat(filter.matches(cellEvent(sim = 1))).isTrue()
        assertThat(filter.matches(cellEvent(sim = 0))).isFalse()
        assertThat(filter.matches(netTypeEvent(sim = 1))).isFalse()
        assertThat(filter.matches(cellEvent(sim = 1, confidence = Confidence.CONFIDENCE_LOW))).isFalse()
    }

    @Test
    fun busStatsRejectNegativeCounters() {
        assertThat(BusStats.EMPTY).isEqualTo(BusStats(0, 0, 0, 0))
        assertFailsWith<IllegalArgumentException> { BusStats(published = -1, dropped = 0, reorderWindowMs = 0, lagMs = 0) }
        assertFailsWith<IllegalArgumentException> { BusStats(published = 0, dropped = -1, reorderWindowMs = 0, lagMs = 0) }
        assertFailsWith<IllegalArgumentException> { BusStats(published = 0, dropped = 0, reorderWindowMs = -1, lagMs = 0) }
        assertFailsWith<IllegalArgumentException> { BusStats(published = 0, dropped = 0, reorderWindowMs = 0, lagMs = -1) }
        assertThat(BusStats(Long.MAX_VALUE, Long.MAX_VALUE, 0, 0).published).isEqualTo(Long.MAX_VALUE)
    }
}
