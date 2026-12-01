package dev.nightjar.mast.store.export.collect

import dev.nightjar.mast.store.api.PinReason
import dev.nightjar.mast.store.api.PinRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CollectWindowsTest {

    private fun pin(fromMs: Long, toMs: Long, simId: Long? = null) =
        PinRow(fromMs = fromMs, toMs = toMs, simId = simId, reason = PinReason.USER, createdMs = 0)

    @Test
    fun pinWindowIncludesThePinEnd() {
        val window = Window.ofPin(pin(100, 200))!!
        assertEquals(Window(100, 201, null), window)
        assertTrue(window.covers(200, 5))
        assertFalse(window.covers(201, 5))
        assertFalse(window.covers(99, 5))
    }

    @Test
    fun damagedPinGivesNoWindow() {
        assertNull(Window.ofPin(pin(200, 100)))
        assertNull(Window.ofPin(pin(Long.MAX_VALUE, Long.MAX_VALUE)))
    }

    @Test
    fun pinEndingAtTheLastMillisecondSaturates() {
        assertEquals(Window(5, Long.MAX_VALUE, null), Window.ofPin(pin(5, Long.MAX_VALUE)))
    }

    @Test
    fun windowNeedsStartBeforeEnd() {
        assertFailsWith<IllegalArgumentException> { Window(5, 5, null) }
    }

    @Test
    fun simWindowCoversOnlyThatSim() {
        val window = Window(0, 10, 1)
        assertTrue(window.covers(5, 1))
        assertFalse(window.covers(5, 2))
        assertFalse(window.covers(5, null))
        assertTrue(Window(0, 10, null).covers(5, null))
    }

    @Test
    fun incidentWindowRunsToCloseOrLastActivity() {
        val open = CollectorFixture.incident(1, openedMs = 100, lastMs = 300)
        assertEquals(listOf(Window(100, 301, null)), Window.ofIncident(open, emptyList()))

        val closed = CollectorFixture.incident(1, openedMs = 100, lastMs = 300, closedMs = 500)
        assertEquals(listOf(Window(100, 501, 1), Window(100, 501, 2)), Window.ofIncident(closed, listOf(2, 1, 2)))
    }

    @Test
    fun incidentWithLastBeforeOpenStillGetsOneMillisecond() {
        val odd = CollectorFixture.incident(1, openedMs = 100, lastMs = 50)
        assertEquals(listOf(Window(100, 101, null)), Window.ofIncident(odd, emptyList()))
        val atEnd = CollectorFixture.incident(1, openedMs = Long.MAX_VALUE, lastMs = Long.MAX_VALUE)
        assertEquals(emptyList<Window>(), Window.ofIncident(atEnd, emptyList()))
    }

    @Test
    fun overlappingAndTouchingWindowsShareOneSpan() {
        val index = SpanIndex.of(
            listOf(Window(10, 20, 1), Window(20, 30, null), Window(15, 25, 2), Window(40, 50, null), Window(10, 20, 1)),
        )
        assertEquals(listOf(10L to 30L, 40L to 50L), index.spans.map { it.fromMs to it.toMs })
        assertEquals(3, index.spans[0].windows.size)
        assertEquals(10L, index.fromMs)
    }

    @Test
    fun coverageUsesTheWindowsOfTheSpan() {
        val index = SpanIndex.of(listOf(Window(10, 20, 1), Window(40, 50, null)))
        assertTrue(index.covers(15, 1))
        assertFalse(index.covers(15, 2))
        assertTrue(index.containsTime(15))
        assertTrue(index.covers(45, 2))
        assertFalse(index.covers(30, null))
        assertFalse(index.containsTime(30))
        assertFalse(index.covers(50, null))
        assertFalse(index.covers(9, 1))
    }

    @Test
    fun noWindowsGiveNoSpans() {
        val index = SpanIndex.of(emptyList())
        assertTrue(index.spans.isEmpty())
        assertNull(index.fromMs)
        assertFalse(index.covers(0, null))
    }
}
