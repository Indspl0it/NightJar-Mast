package dev.nightjar.mast.detection.bus

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class DeliveryQueueTest {
    private fun delivery(seq: Long, releasedNs: Long = 0) =
        Delivery(BusEnvelope(event(tsNs = seq * MS, seq = seq), late = false), releasedNs)

    private suspend fun DeliveryQueue.takeSeq(): Long? = take()?.envelope?.event?.seq

    @Test
    fun takeReturnsEventsInPutOrder() = runTest {
        val queue = DeliveryQueue(capacityPerLane = 4, policy = DeliveryPolicy.BLOCKING_SUSPEND)
        for (seq in 1L..3L) assertThat(queue.put(0, delivery(seq))).isTrue()
        assertThat(List(3) { queue.takeSeq() }).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(queue.size).isEqualTo(0)
    }

    @Test
    fun takeReturnsTheOldestReleaseOverAllLanesAndKeepsPutOrderOnTies() = runTest {
        val queue = DeliveryQueue(capacityPerLane = 4, policy = DeliveryPolicy.BLOCKING_SUSPEND)
        queue.put(0, delivery(1, releasedNs = 30))
        queue.put(0, delivery(2, releasedNs = 50))
        queue.put(1, delivery(3, releasedNs = 10))
        queue.put(1, delivery(4, releasedNs = 30))
        queue.put(-1, delivery(5, releasedNs = 30))
        assertThat(queue.size).isEqualTo(5)
        assertThat(List(5) { queue.takeSeq() }).containsExactly(3L, 1L, 4L, 5L, 2L).inOrder()
    }

    @Test
    fun dropOldestRemovesTheOldestEventOfTheFullLaneAndCountsIt() = runTest {
        val queue = DeliveryQueue(capacityPerLane = 2, policy = DeliveryPolicy.DROP_OLDEST)
        queue.put(1, delivery(9))
        for (seq in 1L..5L) assertThat(queue.put(0, delivery(seq))).isTrue()
        assertThat(queue.dropped).isEqualTo(3)
        assertThat(queue.size).isEqualTo(3)
        assertThat(List(3) { queue.takeSeq() }).containsExactly(9L, 4L, 5L).inOrder()
    }

    @Test
    fun blockingPutWaitsForSpaceAndThenGoesOn() = runTest {
        val queue = DeliveryQueue(capacityPerLane = 1, policy = DeliveryPolicy.BLOCKING_SUSPEND)
        queue.put(0, delivery(1))
        val second = async { queue.put(0, delivery(2)) }
        runCurrent()
        assertThat(second.isCompleted).isFalse()

        assertThat(queue.takeSeq()).isEqualTo(1L)
        runCurrent()
        assertThat(second.await()).isTrue()
        assertThat(queue.takeSeq()).isEqualTo(2L)
        assertThat(queue.dropped).isEqualTo(0)
    }

    @Test
    fun aFullLaneDoesNotHoldAnotherLane() = runTest {
        val queue = DeliveryQueue(capacityPerLane = 1, policy = DeliveryPolicy.BLOCKING_SUSPEND)
        queue.put(0, delivery(1))
        val waiting = async { queue.put(0, delivery(2)) }
        runCurrent()
        assertThat(waiting.isCompleted).isFalse()

        // Lane 1 has its own space, so its put returns at once.
        assertThat(queue.put(1, delivery(3, releasedNs = 5))).isTrue()
        assertThat(waiting.isCompleted).isFalse()

        assertThat(queue.takeSeq()).isEqualTo(1L)
        runCurrent()
        assertThat(waiting.await()).isTrue()
        assertThat(List(2) { queue.takeSeq() }).containsExactly(2L, 3L)
    }

    @Test
    fun takeFromOneLaneDoesNotWakeAWaiterOfAnotherLaneWithoutSpace() = runTest {
        val queue = DeliveryQueue(capacityPerLane = 1, policy = DeliveryPolicy.BLOCKING_SUSPEND)
        queue.put(0, delivery(1, releasedNs = 10))
        queue.put(1, delivery(2, releasedNs = 5))
        val waiting = async { queue.put(0, delivery(3)) }
        runCurrent()
        assertThat(queue.takeSeq()).isEqualTo(2L) // From lane 1: lane 0 is still full.
        runCurrent()
        assertThat(waiting.isCompleted).isFalse()
        assertThat(queue.takeSeq()).isEqualTo(1L)
        runCurrent()
        assertThat(waiting.await()).isTrue()
    }

    @Test
    fun takeWaitsForAnEvent() = runTest {
        val queue = DeliveryQueue(capacityPerLane = 1, policy = DeliveryPolicy.BLOCKING_SUSPEND)
        val taken = async { queue.takeSeq() }
        runCurrent()
        assertThat(taken.isCompleted).isFalse()
        queue.put(3, delivery(7))
        assertThat(taken.await()).isEqualTo(7L)
    }

    @Test
    fun closeDiscardsQueuedEventsAndWakesEveryWaiter() = runTest {
        val full = DeliveryQueue(capacityPerLane = 1, policy = DeliveryPolicy.BLOCKING_SUSPEND)
        full.put(0, delivery(1))
        full.put(1, delivery(2))
        val waitingPut = async { full.put(0, delivery(3)) }
        runCurrent()
        full.close()
        assertThat(waitingPut.await()).isFalse()
        assertThat(full.discardedOnClose).isEqualTo(2)
        assertThat(full.size).isEqualTo(0)
        assertThat(full.take()).isNull()
        assertThat(full.put(2, delivery(4))).isFalse()

        val empty = DeliveryQueue(capacityPerLane = 1, policy = DeliveryPolicy.BLOCKING_SUSPEND)
        val waitingTake = async { empty.take() }
        runCurrent()
        empty.close()
        empty.close()
        assertThat(waitingTake.await()).isNull()
    }

    @Test
    fun aCancelledWaitingPutDoesNotStrandTheNextPutOfTheLane() = runTest {
        val queue = DeliveryQueue(capacityPerLane = 1, policy = DeliveryPolicy.BLOCKING_SUSPEND)
        queue.put(0, delivery(1))
        val cancelled = launch { queue.put(0, delivery(2)) }
        runCurrent()
        queue.take()
        cancelled.cancel()
        runCurrent()
        val next = async { queue.put(0, delivery(3)) }
        runCurrent()
        assertThat(next.await()).isTrue()
        assertThat(queue.takeSeq()).isEqualTo(3L)
    }

    @Test
    fun oldestReleaseTimeIsTheOldestHeadOverAllLanes() = runTest {
        val queue = DeliveryQueue(capacityPerLane = 3, policy = DeliveryPolicy.BLOCKING_SUSPEND)
        assertThat(queue.oldestReleasedNs()).isNull()
        queue.put(0, delivery(1, releasedNs = 40))
        queue.put(1, delivery(2, releasedNs = 90))
        assertThat(queue.oldestReleasedNs()).isEqualTo(40)
        queue.take()
        assertThat(queue.oldestReleasedNs()).isEqualTo(90)
    }

    @Test
    fun aQueueNeedsSpaceForOneEvent() {
        assertFailsWith<IllegalArgumentException> {
            DeliveryQueue(capacityPerLane = 0, policy = DeliveryPolicy.DROP_OLDEST)
        }
    }
}
