package dev.nightjar.mast.detection.bus

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertFailsWith

class ReorderBufferTest {
    private val counters = ReorderCounters()

    private fun buffer(windowNs: Long = WINDOW_NS, maxEvents: Int = 4096) = ReorderBuffer(windowNs, maxEvents, counters)

    @Test
    fun outOfOrderEventsInsideTheWindowLeaveSortedAndNotLate() {
        val buffer = buffer()
        assertThat(buffer.offer(event(tsNs = 1_100 * MS, seq = 3), nowNs = 1_110 * MS)).isEmpty()
        assertThat(buffer.offer(event(tsNs = 1_050 * MS, seq = 1), nowNs = 1_120 * MS)).isEmpty()
        assertThat(buffer.offer(event(tsNs = 1_080 * MS, seq = 2), nowNs = 1_130 * MS)).isEmpty()

        // Nothing is due before the earliest event is one window old.
        assertThat(buffer.releaseDue(1_300 * MS)).isEmpty()

        val out = buffer.releaseDue(1_400 * MS)
        assertThat(out.map { it.event.seq }).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(out.none { it.late }).isTrue()
        assertThat(buffer.size).isEqualTo(0)
        assertThat(counters.late.get()).isEqualTo(0)
    }

    @Test
    fun tiesAreBrokenBySourceThenSequence() {
        val buffer = buffer()
        val now = 1_000 * MS
        buffer.offer(event(tsNs = now, seq = 1, source = Source.SOURCE_QMI), now)
        buffer.offer(event(tsNs = now, seq = 9, source = Source.SOURCE_F3), now)
        buffer.offer(event(tsNs = now, seq = 2, source = Source.SOURCE_F3), now)
        val out = buffer.releaseDue(now + WINDOW_NS + 1)
        assertThat(out.map { it.event.key() }).containsExactly("1000/1/2", "1000/1/9", "1000/4/1").inOrder()
    }

    @Test
    fun equalKeysKeepTheirArrivalOrder() {
        val buffer = buffer()
        val now = 1_000 * MS
        val first = event(tsNs = now, seq = 5)
        val second = first.copy(backend = "aosp")
        buffer.offer(first, now)
        buffer.offer(second, now)
        assertThat(buffer.releaseDue(now + WINDOW_NS + 1).map { it.event }).containsExactly(first, second).inOrder()
    }

    @Test
    fun anEventOlderThanTheWindowIsDeliveredAtOnceWithTheLateFlag() {
        val buffer = buffer()
        val now = 1_000 * MS
        val old = event(tsNs = now - WINDOW_NS - 1, seq = 1)
        assertThat(buffer.offer(old, now)).containsExactly(BusEnvelope(old, late = true))
        assertThat(buffer.size).isEqualTo(0)
        assertThat(counters.late.get()).isEqualTo(1)
    }

    @Test
    fun anEventExactlyOneWindowOldIsStillOnTime() {
        val buffer = buffer()
        val now = 1_000 * MS
        assertThat(buffer.offer(event(tsNs = now - WINDOW_NS, seq = 1), now)).isEmpty()
        assertThat(buffer.nextDueNs()).isEqualTo(now + 1)
        assertThat(buffer.releaseDue(now)).isEmpty()
        assertThat(buffer.releaseDue(now + 1).single().late).isFalse()
    }

    @Test
    fun anOnTimeEventWithTheSameTimeAsAHeldEventStillSortsFirst() {
        val buffer = buffer()
        val ts = 1_000 * MS
        buffer.offer(event(tsNs = ts, seq = 9), nowNs = ts)
        // Arrives exactly one window after its time, at the moment the held event's window ends.
        val out = buffer.offer(event(tsNs = ts, seq = 2), nowNs = ts + WINDOW_NS)
        assertThat(out).isEmpty()
        assertThat(buffer.releaseDue(ts + WINDOW_NS + 1).map { it.event.seq }).containsExactly(2L, 9L).inOrder()
    }

    @Test
    fun dueEventsLeaveBeforeALateEventThatArrivesWithThem() {
        val buffer = buffer()
        buffer.offer(event(tsNs = 1_000 * MS, seq = 1), nowNs = 1_000 * MS)
        val out = buffer.offer(event(tsNs = 500 * MS, seq = 2), nowNs = 1_300 * MS)
        assertThat(out.map { it.event.seq to it.late }).containsExactly(1L to false, 2L to true).inOrder()
    }

    @Test
    fun aFullBufferReleasesItsEarliestEventEarlyAndKeepsTheOrder() {
        val buffer = buffer(maxEvents = 1)
        val now = 1_000 * MS
        assertThat(buffer.offer(event(tsNs = now + 1 * MS, seq = 1), now)).isEmpty()
        val first = buffer.offer(event(tsNs = now + 2 * MS, seq = 2), now)
        assertThat(first.map { it.event.seq to it.late }).containsExactly(1L to false)
        val second = buffer.offer(event(tsNs = now + 3 * MS, seq = 3), now)
        assertThat(second.map { it.event.seq to it.late }).containsExactly(2L to false)
        assertThat(counters.forced.get()).isEqualTo(2)

        // Event 2 is already delivered, so an event that sorts before it is late.
        val behind = buffer.offer(event(tsNs = now + 1 * MS + 500_000, seq = 4), now)
        assertThat(behind.map { it.event.seq to it.late }).containsExactly(4L to true)
        assertThat(buffer.size).isEqualTo(1)
    }

    @Test
    fun anEventFarAheadOfTheClockIsLateAndDoesNotMoveTheOrder() {
        val buffer = buffer()
        val now = 1_000 * MS
        val ahead = event(tsNs = now + WINDOW_NS + 1, seq = 1)
        assertThat(buffer.offer(ahead, now)).containsExactly(BusEnvelope(ahead, late = true))
        assertThat(counters.clockAhead.get()).isEqualTo(1)
        assertThat(counters.late.get()).isEqualTo(1)

        // The order is not pushed into the future: a normal event after it is held and on time.
        assertThat(buffer.offer(event(tsNs = now, seq = 2), now + 1)).isEmpty()
        assertThat(buffer.releaseDue(now + WINDOW_NS + 1).single().late).isFalse()
    }

    @Test
    fun anEventSlightlyAheadOfTheClockWaitsOneWindowFromItsArrival() {
        val buffer = buffer()
        val now = 1_000 * MS
        buffer.offer(event(tsNs = now + 100 * MS, seq = 1), now)
        assertThat(buffer.nextDueNs()).isEqualTo(now + WINDOW_NS + 1)
    }

    @Test
    fun aZeroWindowPassesEventsThroughInArrivalOrder() {
        val buffer = buffer(windowNs = 0)
        val a = buffer.offer(event(tsNs = 50 * MS, seq = 1), nowNs = 1_000 * MS)
        val b = buffer.offer(event(tsNs = 60 * MS, seq = 2), nowNs = 1_000 * MS)
        val c = buffer.offer(event(tsNs = 55 * MS, seq = 3), nowNs = 1_000 * MS)
        assertThat((a + b + c).map { it.event.seq to it.late })
            .containsExactly(1L to false, 2L to false, 3L to true).inOrder()
        assertThat(buffer.size).isEqualTo(0)
        assertThat(buffer.nextDueNs()).isNull()
    }

    @Test
    fun anEmptyBufferHasNothingDue() {
        val buffer = buffer()
        assertThat(buffer.nextDueNs()).isNull()
        assertThat(buffer.releaseDue(Long.MAX_VALUE)).isEmpty()
    }

    @Test
    fun extremeTimesDoNotOverflow() {
        val buffer = buffer()
        val oldest = event(tsNs = Long.MIN_VALUE, seq = 1)
        assertThat(buffer.offer(oldest, nowNs = 0).single().late).isTrue()

        val newest = event(tsNs = Long.MAX_VALUE, seq = 2)
        assertThat(buffer.offer(newest, nowNs = Long.MAX_VALUE - 10)).isEmpty()
        assertThat(buffer.nextDueNs()).isEqualTo(Long.MAX_VALUE)
        assertThat(buffer.releaseDue(Long.MAX_VALUE).single().event).isEqualTo(newest)
    }

    @Test
    fun invalidLimitsAreRefused() {
        assertFailsWith<IllegalArgumentException> { ReorderBuffer(-1, 1, counters) }
        assertFailsWith<IllegalArgumentException> { ReorderBuffer(WINDOW_NS, 0, counters) }
    }
}
