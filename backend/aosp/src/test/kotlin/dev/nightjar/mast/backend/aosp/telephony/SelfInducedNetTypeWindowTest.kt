package dev.nightjar.mast.backend.aosp.telephony

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SelfInducedNetTypeWindowTest {

    private var now: Long = 50 * SECOND
    private val window = SelfInducedNetTypeWindow(elapsedNanos = { now })

    @Test
    fun nothingRecordedIsNeverWithin() {
        assertFalse(window.isWithin(slot = 0, nowNanos = now, windowNanos = 10 * SECOND))
    }

    @Test
    fun recordCountsUpToTheEndOfTheWindowInclusive() {
        window.record(0)

        assertTrue(window.isWithin(0, now + 10 * SECOND, 10 * SECOND))
        assertFalse(window.isWithin(0, now + 10 * SECOND + 1, 10 * SECOND))
    }

    @Test
    fun recordIsPerSlot() {
        window.record(1)

        assertTrue(window.isWithin(1, now, 10 * SECOND))
        assertFalse(window.isWithin(0, now, 10 * SECOND))
    }

    @Test
    fun recordLaterThanTheQueryTimeCountsAsWithin() {
        window.record(0)

        assertTrue(window.isWithin(0, now - SECOND, 10 * SECOND))
    }

    @Test
    fun laterRecordReplacesTheEarlierOne() {
        window.record(0)
        now += 20 * SECOND
        window.record(0)

        assertTrue(window.isWithin(0, now + 5 * SECOND, 10 * SECOND))
    }

    @Test
    fun invalidSlotsAreIgnored() {
        window.record(-1)
        window.record(8)

        assertFalse(window.isWithin(-1, now, 10 * SECOND))
        assertFalse(window.isWithin(8, now, 10 * SECOND))
    }

    private companion object {
        const val SECOND: Long = 1_000_000_000L
    }
}
