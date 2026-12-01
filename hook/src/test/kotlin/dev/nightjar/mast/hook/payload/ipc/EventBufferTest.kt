package dev.nightjar.mast.hook.payload.ipc

import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EventBufferTest {
    private fun bytes(size: Int = 1) = ByteArray(size)

    private fun EventBuffer.drain(): List<PendingEvent> = generateSequence { poll() }.toList()

    private fun EventBuffer.drainSeqs(): List<Long> = drain().map { it.channelSeq }

    @Test
    fun offeredEventsGetGrowingSequenceNumbersFromOne() {
        val buffer = EventBuffer(3)
        assertTrue(buffer.offer(bytes()))
        assertTrue(buffer.offer(bytes()))
        assertEquals(listOf(1L, 2L), buffer.drainSeqs())
        assertTrue(buffer.offer(bytes()))
        assertEquals(listOf(3L), buffer.drainSeqs(), "numbers continue after the buffer is empty")
    }

    @Test
    fun aFullBufferDropsTheOldestAndCountsIt() {
        val buffer = EventBuffer(3)
        assertTrue(buffer.offer(bytes()))
        assertTrue(buffer.offer(bytes()))
        assertTrue(buffer.offer(bytes()))
        assertFalse(buffer.offer(bytes()))
        assertFalse(buffer.offer(bytes()))
        assertEquals(2L, buffer.droppedTotal)
        assertEquals(listOf(3L, 4L, 5L), buffer.drainSeqs())
    }

    @Test
    fun theByteLimitDropsTheOldestUntilTheNewEventFits() {
        val buffer = EventBuffer(capacity = 10, maxBytes = 10)
        assertTrue(buffer.offer(bytes(4)))
        assertTrue(buffer.offer(bytes(4)))
        assertEquals(8L, buffer.byteCount)
        assertFalse(buffer.offer(bytes(4)), "4 + 4 + 4 bytes is more than 10")
        assertEquals(1L, buffer.droppedTotal)
        assertEquals(8L, buffer.byteCount)
        assertFalse(buffer.offer(bytes(9)), "9 bytes need both older events to go")
        assertEquals(3L, buffer.droppedTotal)
        assertEquals(listOf(4L), buffer.drainSeqs())
        assertEquals(0L, buffer.byteCount)
    }

    @Test
    fun anEventExactlyAtTheByteLimitFits() {
        val buffer = EventBuffer(capacity = 10, maxBytes = 10)
        assertTrue(buffer.offer(bytes(10)))
        assertEquals(0L, buffer.droppedTotal)
        assertEquals(10L, buffer.byteCount)
    }

    @Test
    fun anEventLargerThanTheByteLimitIsDroppedAloneWithoutANumber() {
        val buffer = EventBuffer(capacity = 10, maxBytes = 4)
        assertTrue(buffer.offer(bytes(2)))
        assertFalse(buffer.offer(bytes(5)))
        assertEquals(1L, buffer.droppedTotal)
        assertEquals(1, buffer.size, "the older event stays")
        assertTrue(buffer.offer(bytes(1)))
        assertEquals(listOf(1L, 2L), buffer.drainSeqs(), "the dropped event used no number")
    }

    @Test
    fun anEmptyEventIsKept() {
        val buffer = EventBuffer(capacity = 2, maxBytes = 1)
        assertTrue(buffer.offer(ByteArray(0)))
        assertTrue(buffer.offer(ByteArray(0)))
        assertEquals(0L, buffer.byteCount)
        assertEquals(listOf(1L, 2L), buffer.drainSeqs())
    }

    @Test
    fun anEventPutBackGoesInFront() {
        val buffer = EventBuffer(3)
        buffer.offer(bytes())
        buffer.offer(bytes())
        val first = buffer.poll()
        assertEquals(1L, first?.channelSeq)
        buffer.requeueFirst(checkNotNull(first))
        assertEquals(listOf(1L, 2L), buffer.drainSeqs())
        assertEquals(0L, buffer.droppedTotal)
    }

    @Test
    fun anEventPutBackIntoAFullBufferIsTheOneDropped() {
        val buffer = EventBuffer(2)
        buffer.offer(bytes())
        val inFlight = checkNotNull(buffer.poll())
        buffer.offer(bytes())
        buffer.offer(bytes())
        buffer.requeueFirst(inFlight)
        assertEquals(1L, buffer.droppedTotal)
        assertEquals(listOf(2L, 3L), buffer.drainSeqs())
    }

    @Test
    fun anEventPutBackPastTheByteLimitIsTheOneDropped() {
        val buffer = EventBuffer(capacity = 10, maxBytes = 10)
        buffer.offer(bytes(6))
        val inFlight = checkNotNull(buffer.poll())
        assertEquals(0L, buffer.byteCount)
        buffer.offer(bytes(6))
        buffer.requeueFirst(inFlight)
        assertEquals(1L, buffer.droppedTotal)
        assertEquals(6L, buffer.byteCount)
        assertEquals(listOf(2L), buffer.drainSeqs())
    }

    @Test
    fun anEmptyBufferGivesNothing() {
        val buffer = EventBuffer(1)
        assertNull(buffer.poll())
        assertEquals(0, buffer.size)
        assertEquals(0L, buffer.byteCount)
    }

    @Test
    fun theBytesAreKeptAsGiven() {
        val buffer = EventBuffer(1)
        val payload = byteArrayOf(9, 8, 7)
        buffer.offer(payload)
        assertSame(payload, buffer.poll()?.bytes)
    }

    @Test
    fun theLimitsMustBePositive() {
        assertFailsWith<IllegalArgumentException> { EventBuffer(0) }
        assertFailsWith<IllegalArgumentException> { EventBuffer(-1) }
        assertFailsWith<IllegalArgumentException> { EventBuffer(1, maxBytes = 0) }
        assertFailsWith<IllegalArgumentException> { EventBuffer(1, maxBytes = -1) }
    }

    @Test
    fun concurrentProducersLoseNothingUncounted() {
        val buffer = EventBuffer(100)
        val threads = (0 until 8).map {
            Thread {
                repeat(1_000) { buffer.offer(bytes()) }
            }
        }
        threads.forEach(Thread::start)
        threads.forEach { it.join() }
        assertEquals(100, buffer.size)
        assertEquals(7_900L, buffer.droppedTotal)
    }

    @Test
    fun concurrentProducersGetSequenceNumbersInBufferOrder() {
        val workers = 8
        val perWorker = 2_000
        val buffer = EventBuffer(capacity = workers * perWorker, maxBytes = Long.MAX_VALUE)
        val start = CountDownLatch(1)
        val threads = (0 until workers).map { worker ->
            Thread {
                start.await()
                repeat(perWorker) { index ->
                    // Two bytes name the worker and the low bits of its counter.
                    buffer.offer(byteArrayOf(worker.toByte(), index.toByte()))
                }
            }
        }
        threads.forEach(Thread::start)
        start.countDown()
        threads.forEach { it.join() }

        val drained = buffer.drain()
        assertEquals(0L, buffer.droppedTotal)
        assertEquals(
            (1L..(workers * perWorker).toLong()).toList(),
            drained.map { it.channelSeq },
            "the oldest event in the buffer always has the lowest number",
        )
        // Each producer's own events also stay in the order it offered them.
        (0 until workers).forEach { worker ->
            val order = drained.filter { it.bytes[0] == worker.toByte() }.map { it.bytes[1] }
            assertEquals((0 until perWorker).map { it.toByte() }, order, "worker $worker")
        }
    }
}
