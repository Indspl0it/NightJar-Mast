package dev.nightjar.mast.hook.payload.ipc

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UrgentEventBufferTest {
    /** An event of [size] bytes whose first byte is [tag], so the test can tell events apart. */
    private fun bytes(tag: Int, size: Int = 1) = ByteArray(size).also { it[0] = tag.toByte() }

    private fun EventBuffer.drain(): List<PendingEvent> = generateSequence { poll() }.toList()

    private fun List<PendingEvent>.tags(): List<Int> = map { it.bytes[0].toInt() }

    private fun List<PendingEvent>.seqs(): List<Long> = map { it.channelSeq }

    @Test
    fun anUrgentEventGoesInFrontOfWaitingEvents() {
        val buffer = EventBuffer(10)
        buffer.offer(bytes(1))
        buffer.offer(bytes(2))

        assertTrue(buffer.offerUrgent(bytes(9)))

        val out = buffer.drain()
        assertEquals(listOf(9, 1, 2), out.tags())
        assertEquals(listOf(1L, 2L, 3L), out.seqs(), "Numbers rise in send order")
    }

    @Test
    fun urgentEventsKeepTheirOwnOrder() {
        val buffer = EventBuffer(10)
        buffer.offer(bytes(1))
        buffer.offerUrgent(bytes(8))
        buffer.offerUrgent(bytes(9))

        val out = buffer.drain()
        assertEquals(listOf(8, 9, 1), out.tags())
        assertEquals(listOf(1L, 2L, 3L), out.seqs())
    }

    @Test
    fun anUrgentEventInAnEmptyBufferTakesTheNextNumber() {
        val buffer = EventBuffer(10)
        buffer.offer(bytes(1))
        buffer.poll()

        buffer.offerUrgent(bytes(9))

        assertEquals(listOf(2L), buffer.drain().seqs())
    }

    @Test
    fun anEventPutBackStaysInFrontOfALaterUrgentEvent() {
        // The app may have the event that was put back, so its number must stay the lowest.
        val buffer = EventBuffer(10)
        buffer.offer(bytes(1))
        buffer.offer(bytes(2))
        val inFlight = checkNotNull(buffer.poll())
        buffer.requeueFirst(inFlight)

        buffer.offerUrgent(bytes(9))

        val out = buffer.drain()
        assertEquals(listOf(1, 9, 2), out.tags())
        assertEquals(listOf(1L, 2L, 3L), out.seqs())
    }

    @Test
    fun aFullBufferDropsTheOldestEventThatIsNotUrgent() {
        val buffer = EventBuffer(3)
        buffer.offerUrgent(bytes(9))
        buffer.offer(bytes(1))
        buffer.offer(bytes(2))

        assertFalse(buffer.offer(bytes(3)), "One event was dropped")

        assertEquals(listOf(9, 2, 3), buffer.drain().tags())
        assertEquals(1L, buffer.droppedTotal)
    }

    @Test
    fun anUrgentEventInAFullBufferDropsTheOldestNormalEvent() {
        val buffer = EventBuffer(3)
        buffer.offer(bytes(1))
        buffer.offer(bytes(2))
        buffer.offer(bytes(3))

        assertFalse(buffer.offerUrgent(bytes(9)))

        assertEquals(listOf(9, 2, 3), buffer.drain().tags())
        assertEquals(1L, buffer.droppedTotal)
    }

    @Test
    fun anUrgentEventNeverDropsAnotherUrgentEvent() {
        val buffer = EventBuffer(2)
        buffer.offerUrgent(bytes(8))
        buffer.offerUrgent(bytes(9))

        assertFalse(buffer.offerUrgent(bytes(7)), "The new one is dropped")
        assertFalse(buffer.offer(bytes(1)), "A normal event is dropped too")

        assertEquals(listOf(8, 9), buffer.drain().tags())
        assertEquals(2L, buffer.droppedTotal)
    }

    @Test
    fun theByteLimitAlsoDropsNormalEventsFirst() {
        val buffer = EventBuffer(capacity = 10, maxBytes = 10)
        buffer.offerUrgent(bytes(9, size = 4))
        buffer.offer(bytes(1, size = 4))

        assertFalse(buffer.offerUrgent(bytes(8, size = 4)))

        assertEquals(listOf(9, 8), buffer.drain().tags())
        assertEquals(1L, buffer.droppedTotal)
    }

    @Test
    fun anUrgentEventPutBackIntoAFullBufferIsKept() {
        val buffer = EventBuffer(2)
        buffer.offerUrgent(bytes(9))
        val inFlight = checkNotNull(buffer.poll())
        buffer.offer(bytes(1))
        buffer.offer(bytes(2))

        buffer.requeueFirst(inFlight)

        assertEquals(listOf(9, 2), buffer.drain().tags())
        assertEquals(1L, buffer.droppedTotal)
    }

    @Test
    fun anUrgentEventLargerThanTheByteLimitIsDroppedAlone() {
        val buffer = EventBuffer(capacity = 10, maxBytes = 4)
        buffer.offer(bytes(1))

        assertFalse(buffer.offerUrgent(bytes(9, size = 5)))

        assertEquals(listOf(1), buffer.drain().tags())
        assertEquals(1L, buffer.droppedTotal)
    }

    @Test
    fun numbersStayRisingAfterDropsAndUrgentEvents() {
        val buffer = EventBuffer(4)
        for (tag in 1..6) buffer.offer(bytes(tag))
        buffer.offerUrgent(bytes(9))

        val seqs = buffer.drain().seqs()

        assertEquals(seqs.sorted(), seqs)
        assertEquals(seqs.toSet().size, seqs.size)
    }
}
