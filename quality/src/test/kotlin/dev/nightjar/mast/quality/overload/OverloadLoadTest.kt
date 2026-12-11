package dev.nightjar.mast.quality.overload

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class OverloadLoadTest {

    /** Takes events until [capacity] is reached, then refuses. */
    private class RecordingBus(private val capacity: Int = Int.MAX_VALUE) : EventBus {
        val taken = mutableListOf<Pair<NormalizedEvent, Long>>()
        var refused = 0
        var nowMs = 0L

        override suspend fun publish(events: List<NormalizedEvent>) {
            events.forEach { tryPublish(it) }
        }

        override fun tryPublish(event: NormalizedEvent): Boolean {
            if (taken.size >= capacity) {
                refused++
                return false
            }
            taken += event to nowMs
            return true
        }

        override fun events(filter: EventFilter): Flow<NormalizedEvent> = emptyFlow()

        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0L, 0L, 0L, 0L))
    }

    @Test
    fun aBurstPublishesSyntheticEventsWithUniqueHighSequenceNumbers() {
        val bus = RecordingBus()
        val load = OverloadLoad(bus, elapsedNs = { 5_000L }, wallMs = { WALL_MS })

        val report = load.burst(OverloadLoad.TYPE_PROBE, sim = 1, count = 10)

        assertThat(report).isEqualTo(OverloadLoad.Report(offered = 10L, accepted = 10L, refused = 0L))
        val events = bus.taken.map { it.first }
        assertThat(events.map { it.seq }.toSet()).hasSize(10)
        assertThat(events.minOf { it.seq }).isGreaterThan(OverloadLoad.seqBase(WALL_MS))
        for (event in events) {
            assertThat(event.generic_event?.type).isEqualTo(OverloadLoad.TYPE_PROBE)
            assertThat(event.generic_event?.fields).isEmpty()
            assertThat(event.sim).isEqualTo(1)
            assertThat(event.source).isEqualTo(Source.SOURCE_APP)
            assertThat(event.backend).isEqualTo(OverloadLoad.BACKEND)
        }
    }

    @Test
    fun sequenceBasesOfDifferentStartTimesNeverOverlapWithinARun() {
        val first = OverloadLoad.seqBase(WALL_MS)
        val second = OverloadLoad.seqBase(WALL_MS + 1L)

        assertThat(second - first).isEqualTo(65_536L)
        assertThat(first).isGreaterThan(1L shl 62)
        assertThat(OverloadLoad.seqBase(-5L)).isEqualTo(1L shl 62)
    }

    @Test
    fun aFullBusRefusesAndTheRefusalsAreCounted() {
        val bus = RecordingBus(capacity = 3)
        val load = OverloadLoad(bus, elapsedNs = { 0L }, wallMs = { WALL_MS })

        val report = load.burst(OverloadLoad.TYPE_LOAD, sim = 0, count = 5)

        assertThat(report).isEqualTo(OverloadLoad.Report(offered = 5L, accepted = 3L, refused = 2L))
    }

    @Test
    fun runPublishesAtTheRateForTheDuration() = runTest {
        val bus = RecordingBus()
        val load = OverloadLoad(bus, elapsedNs = { testScheduler.currentTime * NS_PER_MS }, wallMs = { WALL_MS })

        var report: OverloadLoad.Report? = null
        val job = launch {
            report = load.run(OverloadLoad.TYPE_LOAD, sim = 0, ratePerSecond = 100, durationMs = 2_000L)
        }
        // Record the virtual time of each event.
        while (job.isActive) {
            bus.nowMs = testScheduler.currentTime
            advanceTimeBy(OverloadLoad.STEP_MS)
            runCurrent()
        }

        assertThat(report).isEqualTo(OverloadLoad.Report(offered = 200L, accepted = 200L, refused = 0L))
        // No second holds more than the rate plus one pacing step of events.
        val perSecond = bus.taken.groupingBy { it.second / 1_000L }.eachCount()
        assertThat(perSecond.values.max()).isAtMost(101)
        assertThat(bus.taken.last().second).isAtMost(2_000L)
    }

    @Test
    fun aCancelledRunStopsEarly() = runTest {
        val bus = RecordingBus()
        val load = OverloadLoad(bus, elapsedNs = { testScheduler.currentTime * NS_PER_MS }, wallMs = { WALL_MS })

        val job = launch { load.run(OverloadLoad.TYPE_LOAD, sim = 0, ratePerSecond = 100, durationMs = 60_000L) }
        advanceTimeBy(1_000L)
        job.cancel()
        runCurrent()

        assertThat(job.isCancelled).isTrue()
        assertThat(bus.taken.size).isLessThan(120)
    }

    @Test
    fun onlyTheTestTypesAndKnownSimsAreAllowed() {
        val load = OverloadLoad(RecordingBus(), elapsedNs = { 0L }, wallMs = { 0L })

        assertFailsWith<IllegalArgumentException> { load.burst("rrc.si_value_tag_changed", sim = 0, count = 1) }
        assertFailsWith<IllegalArgumentException> { load.burst(OverloadLoad.TYPE_PROBE, sim = -1, count = 1) }
        assertFailsWith<IllegalArgumentException> { load.burst(OverloadLoad.TYPE_PROBE, sim = 2, count = 1) }
        assertFailsWith<IllegalArgumentException> { load.burst(OverloadLoad.TYPE_PROBE, sim = 0, count = 0) }
        assertFailsWith<IllegalArgumentException> {
            load.burst(OverloadLoad.TYPE_PROBE, sim = 0, count = OverloadLoad.MAX_BURST + 1)
        }
    }

    @Test
    fun runRefusesRatesAndDurationsOutOfRange() = runTest {
        val load = OverloadLoad(RecordingBus(), elapsedNs = { 0L }, wallMs = { 0L })

        assertFailsWith<IllegalArgumentException> { load.run(OverloadLoad.TYPE_LOAD, 0, 0, 1_000L) }
        assertFailsWith<IllegalArgumentException> {
            load.run(OverloadLoad.TYPE_LOAD, 0, OverloadLoad.MAX_RATE_PER_SECOND + 1, 1_000L)
        }
        assertFailsWith<IllegalArgumentException> { load.run(OverloadLoad.TYPE_LOAD, 0, 10, 0L) }
    }

    private companion object {
        const val WALL_MS = 1_700_000_000_000L
        const val NS_PER_MS = 1_000_000L
    }
}
