package dev.nightjar.mast.detection.bus

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class ReorderingEventBusTest {
    private val laneKeys = mutableListOf<Int>()
    private val log = RecordingLog()

    /** Extra clock time that a test adds to stand for a handler that blocks its thread. */
    private var blockedNs = 0L

    private fun TestScope.newBus(
        config: BusConfig = BusConfig(reorderWindowMs = WINDOW_MS),
        scope: CoroutineScope = backgroundScope,
    ) = ReorderingEventBus(
        scope = scope,
        config = config,
        clock = BusClock { testScheduler.currentTime * MS + blockedNs },
        laneDispatcher = { key ->
            laneKeys += key
            StandardTestDispatcher(testScheduler)
        },
        log = log,
    )

    /** Moves the virtual clock to [ms] milliseconds. */
    private fun TestScope.startAt(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private val passThrough = BusConfig(reorderWindowMs = 0)

    @Test
    fun eventsOfOneSimReachSubscribersSortedAfterTheWindow() = runTest {
        startAt(1_000)
        val bus = newBus()
        val received = mutableListOf<BusEnvelope>()
        bus.subscribe("storage") { received += it }
        runCurrent()

        bus.publish(
            listOf(
                event(tsNs = 980 * MS, seq = 3, source = Source.SOURCE_QMI),
                event(tsNs = 950 * MS, seq = 1, source = Source.SOURCE_F3),
                event(tsNs = 970 * MS, seq = 2, source = Source.SOURCE_OTA),
                event(tsNs = 970 * MS, seq = 9, source = Source.SOURCE_F3),
            ),
        )
        advanceTimeBy(150)
        runCurrent()
        assertThat(received).isEmpty()

        advanceTimeBy(300)
        runCurrent()
        assertThat(received.map { it.event.key() })
            .containsExactly("950/1/1", "970/1/9", "970/3/2", "980/4/3").inOrder()
        assertThat(received.none { it.late }).isTrue()
        assertThat(bus.stats.value.published).isEqualTo(4)
        assertThat(bus.stats.value.reorderWindowMs).isEqualTo(WINDOW_MS)
    }

    @Test
    fun anEventOlderThanTheWindowArrivesAtOnceWithTheLateFlag() = runTest {
        startAt(1_000)
        val bus = newBus()
        bus.envelopes().test {
            bus.publish(listOf(event(tsNs = 700 * MS, seq = 1)))
            val envelope = awaitItem()
            assertThat(envelope.late).isTrue()
            assertThat(envelope.event.seq).isEqualTo(1L)
            assertThat(testScheduler.currentTime).isEqualTo(1_000L)
            expectNoEvents()
        }
        assertThat(bus.reorderStats().late).isEqualTo(1)
    }

    @Test
    fun theTrafficOfOneSimNeverWaitsForAnotherSim() = runTest {
        startAt(1_000)
        val bus = newBus()
        val received = mutableListOf<NormalizedEvent>()
        bus.subscribe("storage") { received += it.event }
        runCurrent()

        val flood = (1L..500L).map { event(tsNs = 1_000 * MS, seq = it, sim = 0) }
        bus.publish(flood + event(tsNs = 800 * MS, seq = 1, sim = 1))
        advanceTimeBy(60)
        runCurrent()
        // The SIM 1 event is due 250 ms after its time; the SIM 0 events are not due yet.
        assertThat(received.map { it.sim }).containsExactly(1)

        advanceTimeBy(200)
        runCurrent()
        assertThat(received).hasSize(501)
        assertThat(received.filter { it.sim == 0 }.map { it.seq }).isEqualTo((1L..500L).toList())
        assertThat(laneKeys).containsExactly(0, 1).inOrder()
    }

    @Test
    fun theInterfaceFlowFiltersBySimAndKeepsTheOrder() = runTest {
        val bus = newBus(passThrough)
        bus.events(EventFilter(sims = setOf(SimSlot(1)))).test {
            bus.publish(
                listOf(
                    event(tsNs = 1, seq = 1, sim = 0),
                    event(tsNs = 2, seq = 2, sim = 1),
                    event(tsNs = 3, seq = 3, sim = 1),
                ),
            )
            assertThat(awaitItem().seq).isEqualTo(2L)
            assertThat(awaitItem().seq).isEqualTo(3L)
            expectNoEvents()
        }
    }

    @Test
    fun aSlowDropOldestSubscriberLosesOldEventsAndNeverSlowsOthers() = runTest {
        val bus = newBus(passThrough)
        val gate = CompletableDeferred<Unit>()
        val slowSeen = mutableListOf<Long>()
        val fastSeen = mutableListOf<Long>()
        val slow = bus.subscribe("console", policy = DeliveryPolicy.DROP_OLDEST, capacity = 2) {
            gate.await()
            slowSeen += it.event.seq
        }
        bus.subscribe("recorder") { fastSeen += it.event.seq }
        runCurrent()

        bus.publish(listOf(event(tsNs = 1, seq = 1)))
        runCurrent() // The slow handler now holds event 1.
        val producer = launch { bus.publish((2L..6L).map { event(tsNs = it, seq = it) }) }
        runCurrent()

        assertThat(producer.isCompleted).isTrue()
        assertThat(fastSeen).containsExactly(1L, 2L, 3L, 4L, 5L, 6L).inOrder()
        assertThat(slow.stats.value.dropped).isEqualTo(3)
        assertThat(slow.stats.value.queued).isEqualTo(2)

        gate.complete(Unit)
        runCurrent()
        assertThat(slowSeen).containsExactly(1L, 5L, 6L).inOrder()
    }

    @Test
    fun aBlockingSubscriberHoldsTheLaneButTheProducerNeverWaitsAndTryPublishCountsRefusals() = runTest {
        val bus = newBus(BusConfig(reorderWindowMs = 0, ingressCapacity = 1))
        val gate = CompletableDeferred<Unit>()
        val seen = mutableListOf<Long>()
        bus.subscribe("analyzer-runtime", capacity = 1) {
            if (it.event.seq == 1L) gate.await()
            seen += it.event.seq
        }
        runCurrent()

        assertThat(bus.tryPublish(event(tsNs = 1, seq = 1))).isTrue()
        runCurrent() // The handler holds event 1.
        assertThat(bus.tryPublish(event(tsNs = 2, seq = 2))).isTrue()
        runCurrent() // Event 2 waits in the queue.
        assertThat(bus.tryPublish(event(tsNs = 3, seq = 3))).isTrue()
        runCurrent() // The lane waits for queue space with event 3.
        assertThat(bus.tryPublish(event(tsNs = 4, seq = 4))).isTrue() // Waits in the lane input.
        assertThat(bus.tryPublish(event(tsNs = 5, seq = 5))).isFalse()
        assertThat(bus.stats.value.dropped).isEqualTo(1)

        gate.complete(Unit)
        runCurrent()
        assertThat(seen).containsExactly(1L, 2L, 3L, 4L).inOrder()
        assertThat(bus.stats.value.published).isEqualTo(4)
    }

    @Test
    fun aCancelledPublishKeepsThePrefixAndPublishesNothingAfterIt() = runTest {
        val bus = newBus(BusConfig(reorderWindowMs = 0, ingressCapacity = 1))
        val gate = CompletableDeferred<Unit>()
        val seen = mutableListOf<Long>()
        bus.subscribe("analyzer-runtime", capacity = 1) {
            if (it.event.seq == 1L) gate.await()
            seen += it.event.seq
        }
        runCurrent()

        // Event 1 in the handler, 2 in the queue, 3 in the lane, 4 in the lane input, 5 suspended.
        val producer = launch { bus.publish((1L..5L).map { event(tsNs = it, seq = it) }) }
        runCurrent()
        assertThat(producer.isCompleted).isFalse()
        producer.cancel()
        runCurrent()

        gate.complete(Unit)
        runCurrent()
        assertThat(seen).containsExactly(1L, 2L, 3L, 4L).inOrder()

        bus.publish(listOf(event(tsNs = 6, seq = 6)))
        runCurrent()
        assertThat(seen.last()).isEqualTo(6L)
    }

    @Test
    fun cancellingABlockedSubscriberLetsTheLaneGoOn() = runTest {
        val bus = newBus(passThrough)
        val stuck = bus.subscribe("stuck", capacity = 1) { CompletableDeferred<Unit>().await() }
        val seen = mutableListOf<Long>()
        bus.subscribe("storage") { seen += it.event.seq }
        runCurrent()

        bus.publish((1L..4L).map { event(tsNs = it, seq = it) })
        runCurrent()
        assertThat(seen.size).isLessThan(4)

        stuck.cancel()
        runCurrent()
        assertThat(seen).containsExactly(1L, 2L, 3L, 4L).inOrder()
        assertThat(stuck.isClosed).isTrue()
        assertThat(bus.subscribers().map { it.name }).containsExactly("storage")
    }

    @Test
    fun unknownAndGenericBodiesReachAllTypeSubscribersUnchangedAndSkipTypedOnes() = runTest {
        val bus = newBus(passThrough)
        val storage = mutableListOf<NormalizedEvent>()
        val analyzer = mutableListOf<NormalizedEvent>()
        bus.subscribe("storage") { storage += it.event }
        bus.subscribe("analyzer", filter = EventFilter(types = setOf(EventType.CELL_OBSERVED))) { analyzer += it.event }
        runCurrent()

        val generic = NormalizedEvent(
            seq = 1,
            ts_elapsed_ns = 1 * MS,
            sim = 0,
            source = Source.SOURCE_APP,
            generic_event = GenericEvent(type = "vendor_note", fields = mapOf("key" to "value")),
        )
        // Field 98 is not in this contract version: it decodes as an unknown field.
        val known = NormalizedEvent.ADAPTER.encode(NormalizedEvent(seq = 2, ts_elapsed_ns = 2 * MS, sim = 0))
        val unknown = NormalizedEvent.ADAPTER.decode(known + byteArrayOf(0x90.toByte(), 0x06, 0x01))
        assertThat(unknown.unknownFields.size).isGreaterThan(0)
        val cell = event(tsNs = 3 * MS, seq = 3)

        bus.publish(listOf(generic, unknown, cell))
        runCurrent()

        assertThat(storage).containsExactly(generic, unknown, cell).inOrder()
        assertThat(storage[1].unknownFields).isEqualTo(unknown.unknownFields)
        assertThat(analyzer).containsExactly(cell)
    }

    @Test
    fun aThrowingSubscriberIsLoggedAndRestartsWithItsQueueWhileOthersGoOn() = runTest {
        val bus = newBus(passThrough)
        val flakySeen = mutableListOf<Long>()
        val steadySeen = mutableListOf<Long>()
        val flaky = bus.subscribe("flaky") {
            check(it.event.seq != 2L) { "broken handler" }
            flakySeen += it.event.seq
        }
        bus.subscribe("steady") { steadySeen += it.event.seq }
        runCurrent()

        bus.publish((1L..4L).map { event(tsNs = it, seq = it) })
        runCurrent()

        assertThat(flakySeen).containsExactly(1L, 3L, 4L).inOrder()
        assertThat(steadySeen).containsExactly(1L, 2L, 3L, 4L).inOrder()
        assertThat(flaky.stats.value.failures).isEqualTo(1)
        assertThat(flaky.stats.value.delivered).isEqualTo(3)
        assertThat(flaky.isClosed).isFalse()
        val (message, error) = log.messages.single()
        assertThat(message).contains("flaky")
        assertThat(error).isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun aHandlerThatThrowsAnErrorIsLoggedAndRestartsWithItsQueue() = runTest {
        val bus = newBus(passThrough)
        val seen = mutableListOf<Long>()
        val subscription = bus.subscribe("unfinished") {
            // The same error that the standard library's placeholder function throws.
            if (it.event.seq == 1L) throw NotImplementedError("not written yet")
            seen += it.event.seq
        }
        runCurrent()
        bus.publish((1L..3L).map { event(tsNs = it, seq = it) })
        runCurrent()

        assertThat(seen).containsExactly(2L, 3L).inOrder()
        assertThat(subscription.stats.value.failures).isEqualTo(1)
        assertThat(subscription.isClosed).isFalse()
        assertThat(log.messages.single().second).isInstanceOf(NotImplementedError::class.java)
    }

    @Test
    fun aSlowBlockingSubscriberOnOneSimNeverHoldsAnotherSim() = runTest {
        startAt(1_000)
        val bus = newBus()
        val gate = CompletableDeferred<Unit>()
        val slowSeen = mutableListOf<NormalizedEvent>()
        val fastSeen = mutableListOf<Pair<NormalizedEvent, Long>>()
        bus.subscribe("recorder", capacity = 2) {
            if (it.event.sim == 0 && it.event.seq == 1L) gate.await()
            slowSeen += it.event
        }
        bus.subscribe("analyzer-runtime") { fastSeen += it.event to testScheduler.currentTime }
        runCurrent()

        // SIM 0 floods: the slow subscriber holds event 1, its SIM 0 queue fills, and lane 0 waits.
        bus.publish((1L..50L).map { event(tsNs = 1_000 * MS, seq = it, sim = 0) })
        advanceTimeBy(260)
        runCurrent()
        // SIM 1 publishes while lane 0 waits for the slow subscriber.
        bus.publish(listOf(event(tsNs = 1_260 * MS, seq = 1, sim = 1)))
        advanceTimeBy(260)
        runCurrent()

        val sim1Fast = fastSeen.single { it.first.sim == 1 }
        assertThat(sim1Fast.second - 1_260).isAtMost(WINDOW_MS + 1)
        assertThat(slowSeen.filter { it.sim == 1 }).isEmpty() // The slow handler still waits.
        assertThat(fastSeen.count { it.first.sim == 0 }).isLessThan(50)

        gate.complete(Unit)
        runCurrent()
        assertThat(slowSeen.filter { it.sim == 0 }.map { it.seq }).isEqualTo((1L..50L).toList())
        assertThat(slowSeen.count { it.sim == 1 }).isEqualTo(1)
        assertThat(fastSeen.filter { it.first.sim == 0 }.map { it.first.seq }).isEqualTo((1L..50L).toList())
    }

    @Test
    fun aCancellationExceptionFromTheHandlerItselfCountsAsAFailure() = runTest {
        val bus = newBus(passThrough)
        val seen = mutableListOf<Long>()
        val subscription = bus.subscribe("cancelling") {
            if (it.event.seq == 1L) throw CancellationException("thrown by the handler")
            seen += it.event.seq
        }
        runCurrent()
        bus.publish(listOf(event(tsNs = 1, seq = 1), event(tsNs = 2, seq = 2)))
        runCurrent()
        assertThat(seen).containsExactly(2L)
        assertThat(subscription.stats.value.failures).isEqualTo(1)
    }

    @Test
    fun aHandlerThatSuspendsPastItsBudgetIsCancelledAndCounted() = runTest {
        val bus = newBus(passThrough)
        val seen = mutableListOf<Long>()
        val subscription = bus.subscribe("analyzer-runtime", budgetMs = 5) {
            if (it.event.seq == 1L) delay(10)
            seen += it.event.seq
        }
        runCurrent()
        bus.publish(listOf(event(tsNs = 1, seq = 1), event(tsNs = 2, seq = 2)))
        advanceTimeBy(20)
        runCurrent()

        assertThat(seen).containsExactly(2L)
        assertThat(subscription.stats.value.overBudget).isEqualTo(1)
        assertThat(subscription.stats.value.delivered).isEqualTo(1)
        assertThat(log.messages.single().first).contains("budget")
    }

    @Test
    fun aHandlerThatBlocksPastItsBudgetIsCountedWhenItReturns() = runTest {
        val bus = newBus(passThrough)
        val subscription = bus.subscribe("analyzer-runtime", budgetMs = 5) { blockedNs += 6 * MS }
        runCurrent()
        bus.publish(listOf(event(tsNs = 1, seq = 1)))
        runCurrent()
        assertThat(subscription.stats.value.overBudget).isEqualTo(1)
        assertThat(subscription.stats.value.delivered).isEqualTo(1)
    }

    @Test
    fun theBusChangesNoFieldOfAnEvent() = runTest {
        val bus = newBus(passThrough)
        val seen = mutableListOf<NormalizedEvent>()
        bus.subscribe("storage") { seen += it.event }
        runCurrent()

        val first = event(tsNs = 1, seq = 1).copy(ts_wall_ms = 1_000L, schema_minor = 2)
        val second = event(tsNs = 2, seq = 2).copy(raw_refs = listOf(7L, 9L))
        bus.publish(listOf(first))
        bus.tryPublish(second)
        runCurrent()

        assertThat(seen).containsExactly(first, second).inOrder()
    }

    @Test
    fun extraSimIndexesAndMalformedOnesShareTheOverflowLane() = runTest {
        val bus = newBus(BusConfig(reorderWindowMs = 0, maxLanes = 2))
        val seen = mutableListOf<Int>()
        bus.subscribe("storage") { seen += it.event.sim }
        runCurrent()

        bus.publish(listOf(event(tsNs = 1, seq = 1, sim = 0), event(tsNs = 2, seq = 2, sim = 1)))
        bus.publish(listOf(event(tsNs = 3, seq = 3, sim = 2), event(tsNs = 4, seq = 4, sim = -5)))
        runCurrent()

        assertThat(seen).containsExactly(0, 1, 2, -5)
        assertThat(laneKeys).containsExactly(0, 1, ReorderingEventBus.OVERFLOW_LANE).inOrder()
        assertThat(bus.reorderStats().overflowLane).isEqualTo(2)
    }

    @Test
    fun lagReportsHowLongTheOldestQueuedEventWaits() = runTest {
        val bus = newBus(passThrough)
        val gate = CompletableDeferred<Unit>()
        bus.subscribe("recorder") { gate.await() }
        runCurrent()

        bus.publish(listOf(event(tsNs = 1, seq = 1)))
        runCurrent() // The handler holds event 1.
        bus.publish(listOf(event(tsNs = 2, seq = 2)))
        runCurrent() // Event 2 waits, released at time 0.
        advanceTimeBy(100)
        bus.publish(listOf(event(tsNs = 3, seq = 3)))
        runCurrent()
        assertThat(bus.stats.value.lagMs).isEqualTo(100)

        gate.complete(Unit)
        runCurrent()
        assertThat(bus.stats.value.lagMs).isEqualTo(0)
    }

    @Test
    fun whenTheScopeEndsTheBusCountsHeldEventsEndsFlowsAndRefusesProducers() = runTest {
        startAt(1_000)
        val busJob = Job(backgroundScope.coroutineContext[Job])
        val bus = newBus(scope = CoroutineScope(backgroundScope.coroutineContext + busJob))
        val handlerSubscription = bus.subscribe("storage") { }
        bus.envelopes().test {
            bus.publish(listOf(event(tsNs = 1_000 * MS, seq = 1), event(tsNs = 1_000 * MS, seq = 2)))
            testScheduler.runCurrent()
            busJob.cancel()
            testScheduler.runCurrent()
            awaitComplete()
        }
        assertThat(bus.reorderStats().discardedOnStop).isEqualTo(2)
        assertThat(handlerSubscription.isClosed).isTrue()
        assertThat(bus.subscribers()).isEmpty()
        assertFailsWith<IllegalStateException> { bus.publish(listOf(event(tsNs = 1, seq = 3))) }
        assertThat(bus.tryPublish(event(tsNs = 1, seq = 4))).isFalse()

        // A subscriber that arrives after the stop ends at once.
        bus.envelopes().test { awaitComplete() }
    }

    @Test
    fun anEmptyPublishDoesNothing() = runTest {
        val bus = newBus()
        bus.publish(emptyList())
        runCurrent()
        assertThat(laneKeys).isEmpty()
        assertThat(bus.stats.value.published).isEqualTo(0)
    }

    @Test
    fun invalidSettingsAreRefused() = runTest {
        assertFailsWith<IllegalArgumentException> { BusConfig(reorderWindowMs = -1) }
        assertFailsWith<IllegalArgumentException> { BusConfig(reorderWindowMs = BusConfig.MAX_REORDER_WINDOW_MS + 1) }
        assertFailsWith<IllegalArgumentException> { BusConfig(queueCapacity = 0) }
        assertFailsWith<IllegalArgumentException> { BusConfig(maxLanes = 0) }
        val bus = newBus()
        assertFailsWith<IllegalArgumentException> { bus.subscribe(" ") { } }
        assertFailsWith<IllegalArgumentException> { bus.subscribe("storage", capacity = 0) { } }
        assertFailsWith<IllegalArgumentException> { bus.subscribe("storage", budgetMs = 0) { } }
        assertFailsWith<IllegalArgumentException> { bus.subscribe("storage", context = Job()) { } }
        assertThat(bus.subscribers()).isEmpty()
        assertFailsWith<IllegalArgumentException> { bus.envelopes(capacity = 0) }
        val noJob = object : CoroutineScope {
            override val coroutineContext: CoroutineContext = EmptyCoroutineContext
        }
        assertFailsWith<IllegalArgumentException> { newBus(scope = noJob) }
    }
}
