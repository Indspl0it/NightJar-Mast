package dev.nightjar.mast.downloader.tiles.plan

import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RequestPacerTest {

    private val pacer = RequestPacer()

    @Test
    fun defaultsAreFourPerSecondWithFiftyToTwoHundredFiftyMillisecondGaps() {
        assertEquals(50L, pacer.minGapMs)
        assertEquals(250L, pacer.maxGapMs)
        assertEquals(4, pacer.maxPerSecond)
    }

    @Test
    fun firstRequestStartsAtOnce() {
        assertEquals(0L, pacer.offsetsMs(1, Random(1)).single())
        assertEquals(0, pacer.offsetsMs(0, Random(1)).size)
    }

    @Test
    fun noGapIsShorterThanTheMinimum() {
        val t = pacer.offsetsMs(2000, Random(5))
        for (i in 1 until t.size) assertTrue(t[i] - t[i - 1] >= 50L, "gap at $i")
    }

    @Test
    fun neverMoreThanFourRequestsStartInAnySecond() {
        val t = pacer.offsetsMs(2000, Random(6))
        for (i in 0 until t.size - 4) assertTrue(t[i + 4] - t[i] >= 1000L, "window at $i")
    }

    @Test
    fun capHoldsEvenWhenAllGapsAreTheShortest() {
        val fast = RequestPacer(minGapMs = 50L, maxGapMs = 50L, maxPerSecond = 4)
        val t = fast.offsetsMs(500, Random(1))
        for (i in 0 until t.size - 4) assertTrue(t[i + 4] - t[i] >= 1000L)
    }

    @Test
    fun gapsVaryWithinTheRandomRangeWhenTheCapDoesNotApply() {
        val loose = RequestPacer(minGapMs = 50L, maxGapMs = 250L, maxPerSecond = 1000)
        val t = loose.offsetsMs(500, Random(9))
        val gaps = (1 until t.size).map { t[it] - t[it - 1] }
        assertTrue(gaps.all { it in 50L..250L })
        assertTrue(gaps.toSet().size > 10)
    }

    @Test
    fun sessionAndBatchGiveTheSameOffsetsForTheSameSeed() {
        val session = pacer.newSession(Random(11))
        val fromSession = LongArray(50) { session.nextOffsetMs() }
        assertContentEquals(pacer.offsetsMs(50, Random(11)), fromSession)
    }

    @Test
    fun badSettingsAreRefused() {
        assertFailsWith<IllegalArgumentException> { RequestPacer(minGapMs = 300L, maxGapMs = 250L) }
        assertFailsWith<IllegalArgumentException> { RequestPacer(maxPerSecond = 0) }
        assertFailsWith<IllegalArgumentException> { pacer.offsetsMs(-1) }
    }
}
