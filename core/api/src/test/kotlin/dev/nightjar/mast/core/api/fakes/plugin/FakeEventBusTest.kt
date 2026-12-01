package dev.nightjar.mast.core.api.fakes.plugin

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class FakeEventBusTest {

    private fun cell(seq: Long, sim: Int = 0, confidence: Confidence = Confidence.CONFIDENCE_HIGH) =
        NormalizedEvent(seq = seq, sim = sim, confidence = confidence, cell_observed = CellObserved())

    private fun netType(seq: Long, sim: Int = 0) =
        NormalizedEvent(seq = seq, sim = sim, confidence = Confidence.CONFIDENCE_HIGH, net_type_changed = NetTypeChanged())

    @Test
    fun publishDeliversEventsInOrderPerSimAndRecordsTheBatch() = runTest {
        val bus = FakeEventBus()
        val batch = listOf(cell(1, sim = 0), cell(2, sim = 1), netType(3, sim = 0), cell(4, sim = 1))

        bus.events().test {
            bus.publish(batch)
            assertThat(listOf(awaitItem(), awaitItem(), awaitItem(), awaitItem()).map { it.seq })
                .containsExactly(1L, 2L, 3L, 4L).inOrder()
            expectNoEvents()
        }

        assertThat(bus.publishedBatches).containsExactly(batch)
        assertThat(bus.publishedEvents.filter { it.sim == 0 }.map { it.seq }).containsExactly(1L, 3L).inOrder()
        assertThat(bus.stats.value.published).isEqualTo(4L)
        assertThat(bus.stats.value.dropped).isEqualTo(0L)
    }

    @Test
    fun publishOfAnEmptyListDoesNothingButIsRecorded() = runTest {
        val bus = FakeEventBus()

        bus.publish(emptyList())

        assertThat(bus.publishedBatches).isEmpty()
        assertThat(bus.stats.value).isEqualTo(BusStats.EMPTY)
        assertThat(bus.callLog.calls).containsExactly(PluginCall("publish", listOf(emptyList<NormalizedEvent>())))
    }

    @Test
    fun theBusKeepsEveryEventAsTheProducerMadeIt() = runTest {
        val bus = FakeEventBus()
        val first = cell(1)
        val second = netType(2, sim = 1)
        val third = cell(3)

        bus.publish(listOf(first))
        bus.publish(listOf(second))
        assertThat(bus.tryPublish(third)).isTrue()

        assertThat(bus.publishedEvents).containsExactly(first, second, third).inOrder()
    }

    @Test
    fun theFilterSelectsTypesSimsAndConfidence() = runTest {
        val bus = FakeEventBus()
        val filter = EventFilter(
            types = setOf(EventType.CELL_OBSERVED),
            sims = setOf(SimSlot(1)),
            minConfidence = Confidence.CONFIDENCE_MEDIUM,
        )

        bus.events(filter).test {
            bus.publish(
                listOf(
                    cell(1, sim = 0),
                    netType(2, sim = 1),
                    cell(3, sim = 1, confidence = Confidence.CONFIDENCE_LOW),
                    cell(4, sim = 1),
                    NormalizedEvent(seq = 5, sim = 1, confidence = Confidence.CONFIDENCE_HIGH),
                ),
            )
            assertThat(awaitItem().seq).isEqualTo(4L)
            expectNoEvents()
        }
        assertThat(bus.callLog.callsTo("events").single().args).containsExactly(filter)
    }

    @Test
    fun aNewSubscriberGetsNoOlderEvents() = runTest {
        val bus = FakeEventBus()
        bus.publish(listOf(cell(1)))

        bus.events().test {
            expectNoEvents()
            bus.publish(listOf(cell(2)))
            assertThat(awaitItem().seq).isEqualTo(2L)
        }
        assertThat(bus.stats.value.published).isEqualTo(2L)
    }

    @Test
    fun tryPublishReturnsFalseAndCountsADropWhenTheBufferIsFull() = runTest {
        val bus = FakeEventBus()
        bus.bufferFull = true

        assertThat(bus.tryPublish(cell(1))).isFalse()

        assertThat(bus.stats.value.dropped).isEqualTo(1L)
        assertThat(bus.stats.value.published).isEqualTo(0L)
        assertThat(bus.publishedEvents).isEmpty()

        bus.bufferFull = false
        assertThat(bus.tryPublish(cell(2))).isTrue()
        assertThat(bus.publishedBatches).containsExactly(listOf(cell(2)))
    }

    @Test
    fun tryPublishFailsWhenASlowSubscriberFillsTheRealBuffer() = runTest {
        val bus = FakeEventBus(capacity = 1)
        backgroundScope.launch { bus.events().collect { awaitCancellation() } }
        runCurrent()
        assertThat(bus.subscriptionCount.value).isEqualTo(1)

        val results = (1L..3L).map { seq -> bus.tryPublish(cell(seq)) }

        assertThat(results.last()).isFalse()
        assertThat(bus.stats.value.dropped).isEqualTo(results.count { !it }.toLong())
        assertThat(bus.stats.value.published).isEqualTo(results.count { it }.toLong())
    }

    @Test
    fun publishSuspendsWhileTheBufferIsFullAndResumesAfterwards() = runTest {
        val bus = FakeEventBus()
        bus.bufferFull = true

        val job = launch { bus.publish(listOf(cell(1), cell(2))) }
        runCurrent()
        assertThat(job.isActive).isTrue()
        assertThat(bus.stats.value.published).isEqualTo(0L)

        bus.bufferFull = false
        runCurrent()
        assertThat(job.isCompleted).isTrue()
        assertThat(bus.publishedBatches.single().map { it.seq }).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun aCancelledPublishKeepsOnlyTheAcceptedPrefix() = runTest {
        val bus = FakeEventBus(capacity = 1)
        backgroundScope.launch { bus.events().collect { awaitCancellation() } }
        runCurrent()
        val batch = listOf(cell(1), cell(2), cell(3), cell(4))

        val job = launch { bus.publish(batch) }
        runCurrent()
        assertThat(job.isActive).isTrue()
        job.cancel()
        runCurrent()

        val accepted = bus.publishedBatches.single()
        assertThat(accepted).isNotEmpty()
        assertThat(accepted.size).isLessThan(batch.size)
        assertThat(accepted).isEqualTo(batch.take(accepted.size))
        assertThat(bus.stats.value.published).isEqualTo(accepted.size.toLong())
    }

    @Test
    fun statsReportTheConfiguredReorderWindowAndLagIsAlwaysZero() = runTest {
        val bus = FakeEventBus(reorderWindowMs = 250L)

        assertThat(bus.stats.value).isEqualTo(BusStats(published = 0, dropped = 0, reorderWindowMs = 250L, lagMs = 0))
        bus.publish(listOf(cell(1), cell(2)))
        bus.bufferFull = true
        bus.tryPublish(cell(3))
        assertThat(bus.stats.value).isEqualTo(BusStats(published = 2, dropped = 1, reorderWindowMs = 250L, lagMs = 0))
    }

    @Test
    fun concurrentPublishAndTryPublishRecordTheOrderThatSubscribersSee() = runTest {
        val bus = FakeEventBus(capacity = 4)
        val sentinel = Long.MAX_VALUE
        val received = mutableListOf<NormalizedEvent>()

        withContext(Dispatchers.Default) {
            val collector = launch {
                bus.events().takeWhile { it.seq != sentinel }.collect { received.add(it) }
            }
            bus.subscriptionCount.first { it == 1 }
            val publishers = (0 until 4).map { worker ->
                launch {
                    repeat(50) { i -> bus.publish(listOf(cell(worker * 1_000L + i * 2L, sim = worker % 2))) }
                }
            }
            val tryPublishers = (0 until 4).map { worker ->
                launch {
                    repeat(50) { i -> bus.tryPublish(cell(worker * 1_000L + i * 2L + 1L, sim = worker % 2)) }
                }
            }
            (publishers + tryPublishers).joinAll()
            bus.publish(listOf(cell(sentinel)))
            collector.join()
        }

        val recorded = bus.publishedEvents.dropLast(1)
        assertThat(received).isEqualTo(recorded)
        assertThat(recorded.size.toLong()).isEqualTo(bus.stats.value.published - 1)
        assertThat(bus.stats.value.published + bus.stats.value.dropped).isEqualTo(401L)
    }

    @Test
    fun clearRecordsKeepsTheCounters() = runTest {
        val bus = FakeEventBus()
        bus.publish(listOf(cell(1)))

        bus.clearRecords()

        assertThat(bus.publishedBatches).isEmpty()
        assertThat(bus.publishedEvents).isEmpty()
        assertThat(bus.callLog.calls).isEmpty()
        assertThat(bus.stats.value.published).isEqualTo(1L)
    }

    @Test
    fun everyCallIsRecordedWithItsArguments() = runTest {
        val bus = FakeEventBus()
        val event = cell(1)

        bus.publish(listOf(event))
        bus.tryPublish(event)
        bus.events(EventFilter.ALL)

        assertThat(bus.callLog.methods()).containsExactly("publish", "tryPublish", "events").inOrder()
        assertThat(bus.callLog.callsTo("tryPublish").single().args).containsExactly(event)
    }

    @Test
    fun invalidSettingsAreRefused() {
        assertFailsWith<IllegalArgumentException> { FakeEventBus(capacity = 0) }
        assertFailsWith<IllegalArgumentException> { FakeEventBus(reorderWindowMs = -1L) }
    }
}
