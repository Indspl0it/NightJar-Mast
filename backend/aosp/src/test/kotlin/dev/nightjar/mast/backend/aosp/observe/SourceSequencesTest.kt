package dev.nightjar.mast.backend.aosp.observe

import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SourceSequencesTest {

    @Test
    fun eachSourceCountsFromOneOnItsOwn() {
        val sequences = SourceSequences(setOf(Source.SOURCE_FW, Source.SOURCE_STK))

        assertEquals(1L, sequences.next(Source.SOURCE_FW))
        assertEquals(2L, sequences.next(Source.SOURCE_FW))
        assertEquals(1L, sequences.next(Source.SOURCE_STK))
    }

    @Test
    fun collectorsOfOneSourceShareTheCounter() {
        val sequences = SourceSequences(setOf(Source.SOURCE_FW))
        val first = sequences.counter(Source.SOURCE_FW)
        val second = sequences.counter(Source.SOURCE_FW)

        assertEquals(listOf(1L, 2L, 3L), listOf(first(), second(), first()))
    }

    @Test
    fun advanceMovesEveryCounterButNeverBack() {
        val sequences = SourceSequences(setOf(Source.SOURCE_FW, Source.SOURCE_NFW))
        repeat(10) { sequences.next(Source.SOURCE_FW) }

        sequences.advanceTo(5L)
        assertEquals(11L, sequences.next(Source.SOURCE_FW))
        assertEquals(5L, sequences.next(Source.SOURCE_NFW))

        sequences.advanceTo(0L)
        assertEquals(12L, sequences.next(Source.SOURCE_FW))
    }

    @Test
    fun valuesAboveTheSignedRangeCountAsUnsigned() {
        val sequences = SourceSequences(setOf(Source.SOURCE_FW))

        sequences.advanceTo(Long.MIN_VALUE)
        assertEquals(Long.MIN_VALUE, sequences.next(Source.SOURCE_FW))

        sequences.advanceTo(100L)
        assertEquals(Long.MIN_VALUE + 1, sequences.next(Source.SOURCE_FW), "100 is below 2^63 unsigned")
    }

    @Test
    fun counterStopsAtTheLargestValue() {
        val sequences = SourceSequences(setOf(Source.SOURCE_FW))

        sequences.advanceTo(-1L)
        assertEquals(-1L, sequences.next(Source.SOURCE_FW))
        assertEquals(-1L, sequences.next(Source.SOURCE_FW))
    }

    @Test
    fun unknownSourceIsRefused() {
        val sequences = SourceSequences(setOf(Source.SOURCE_FW))

        assertFailsWith<IllegalArgumentException> { sequences.next(Source.SOURCE_QMI) }
        assertFailsWith<IllegalArgumentException> { sequences.counter(Source.SOURCE_QMI) }
        assertFailsWith<IllegalArgumentException> { SourceSequences(emptySet()) }
    }
}
