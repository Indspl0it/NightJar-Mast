package dev.nightjar.mast.store.retention

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class RetentionPartsTest {

    // ---- Clock guard -------------------------------------------------------------------------

    private val hour = 60L * 60 * 1000

    @Test
    fun firstRunUsesTheWallClock() {
        assertEquals(ClockDecision(5_000, ClockAdjustment.NONE), ClockGuard.decide(5_000, 10, null, null))
    }

    @Test
    fun negativeWallClockIsInvalid() {
        assertEquals(ClockDecision(null, ClockAdjustment.INVALID), ClockGuard.decide(-1, 10, null, null))
    }

    @Test
    fun normalProgressInTheSameBootUsesTheWallClock() {
        val last = ClockMark(wallMs = 1_000_000, elapsedMs = 500)
        val decision = ClockGuard.decide(1_000_000 + hour + 5_000, 500 + hour, last, null)
        assertEquals(ClockAdjustment.NONE, decision.adjustment)
        assertEquals(1_000_000 + hour + 5_000, decision.nowMs)
    }

    @Test
    fun forwardJumpInTheSameBootUsesTheTimeSinceBoot() {
        val last = ClockMark(wallMs = 1_000_000, elapsedMs = 500)
        val decision = ClockGuard.decide(1_000_000 + 1000 * hour, 500 + hour, last, null)
        assertEquals(ClockAdjustment.FORWARD_JUMP_IN_BOOT, decision.adjustment)
        assertEquals(1_000_000 + hour, decision.nowMs)
    }

    @Test
    fun driftInsideTheToleranceIsNotAJump() {
        val last = ClockMark(wallMs = 1_000_000, elapsedMs = 500)
        val decision = ClockGuard.decide(1_000_000 + ClockGuard.DRIFT_TOLERANCE_MS, 500, last, null)
        assertEquals(ClockAdjustment.NONE, decision.adjustment)
    }

    @Test
    fun backwardJumpUsesTheWallClockBecauseItDeletesLess() {
        val last = ClockMark(wallMs = 1_000_000_000, elapsedMs = 500)
        assertEquals(ClockDecision(1_000, ClockAdjustment.NONE), ClockGuard.decide(1_000, 600, last, null))
    }

    @Test
    fun afterABootTheClockMayNotBeFarAfterTheNewestData() {
        val last = ClockMark(wallMs = 1_000_000, elapsedMs = 9_000_000)
        val newest = 2_000_000L
        val far = ClockGuard.decide(newest + 2 * ClockGuard.MAX_AHEAD_AFTER_BOOT_MS, 100, last, newest)
        assertEquals(ClockDecision(newest + ClockGuard.MAX_AHEAD_AFTER_BOOT_MS, ClockAdjustment.FAR_AHEAD_AFTER_BOOT), far)
        val near = ClockGuard.decide(newest + 1_000, 100, last, newest)
        assertEquals(ClockDecision(newest + 1_000, ClockAdjustment.NONE), near)
    }

    @Test
    fun hugeValuesDoNotOverflow() {
        val last = ClockMark(wallMs = Long.MAX_VALUE - 10, elapsedMs = 0)
        assertEquals(ClockAdjustment.NONE, ClockGuard.decide(Long.MAX_VALUE, Long.MAX_VALUE, last, null).adjustment)
        val decision = ClockGuard.decide(Long.MAX_VALUE, 0, null, Long.MAX_VALUE - 1)
        assertEquals(ClockAdjustment.NONE, decision.adjustment)
    }

    @Test
    fun sameBootNeedsAMarkAndATimeSinceBootThatDidNotGoBack() {
        assertFalse(ClockGuard.sameBoot(null, 5))
        assertTrue(ClockGuard.sameBoot(ClockMark(0, 5), 5))
        assertFalse(ClockGuard.sameBoot(ClockMark(0, 5), 4))
    }

    // ---- Holds -------------------------------------------------------------------------------

    @Test
    fun holdsMergeAndEnd() = runTest {
        val holds = RetentionHolds()
        val a = holds.hold(10, 20)
        val b = holds.hold(21, 30)
        holds.hold(50, 60)
        assertEquals(listOf(10L..30L, 50L..60L), holds.activeRanges())

        a.close()
        a.close()
        assertEquals(listOf(21L..30L, 50L..60L), holds.activeRanges())
        b.close()
        assertEquals(listOf(50L..60L), holds.activeRanges())
    }

    @Test
    fun manyHoldsBecomeOneWideRange() = runTest {
        val holds = RetentionHolds()
        repeat(RetentionHolds.MAX_RANGES + 1) { holds.hold(it * 10L, it * 10L + 1) }
        assertEquals(listOf(0L..(RetentionHolds.MAX_RANGES * 10L + 1)), holds.activeRanges())
    }

    @Test
    fun holdToTheEndOfTimeMergesWithoutOverflow() = runTest {
        val holds = RetentionHolds()
        holds.hold(10, Long.MAX_VALUE)
        holds.hold(20, 30)
        assertEquals(listOf(10L..Long.MAX_VALUE), holds.activeRanges())
    }

    @Test
    fun holdThatEndsBeforeItStartsIsRefused() = runTest {
        assertFailsWith<IllegalArgumentException> { RetentionHolds().hold(5, 4) }
        assertTrue(RetentionHolds().activeRanges().isEmpty())
    }

    // ---- Total cap and storage ---------------------------------------------------------------

    @Test
    fun totalCapComputesItsLimits() {
        val cap = TotalCap()
        assertEquals(5_000_000_000L, cap.capBytes)
        assertEquals(4_750_000_000L, cap.startBytes)
        assertEquals(4_500_000_000L, cap.targetBytes)
    }

    @Test
    fun invalidTotalCapIsRefused() {
        assertFailsWith<IllegalArgumentException> { TotalCap(capBytes = 0) }
        assertFailsWith<IllegalArgumentException> { TotalCap(capBytes = TotalCap.MAX_CAP_BYTES + 1) }
        assertFailsWith<IllegalArgumentException> { TotalCap(startPermille = 900, targetPermille = 950) }
        assertFailsWith<IllegalArgumentException> { TotalCap(startPermille = 1_001, targetPermille = 900) }
        assertFailsWith<IllegalArgumentException> { TotalCap(targetPermille = 0) }
    }

    @Test
    fun directoryBudgetAddsFileSizes() = runTest {
        val root = Files.createTempDirectory("budget").toFile()
        try {
            root.resolve("a").writeBytes(ByteArray(10))
            root.resolve("sub").mkdir()
            root.resolve("sub/b").writeBytes(ByteArray(5))
            assertEquals(15L, DirectoryStorageBudget(listOf(root)).usedBytes())
            assertEquals(0L, DirectoryStorageBudget(listOf(root.resolve("missing"))).usedBytes())
        } finally {
            root.resolve("sub/b").delete()
            root.resolve("sub").delete()
            root.resolve("a").delete()
            root.delete()
        }
    }

    @Test
    fun directoryBudgetWithTooManyFilesIsUnknown() = runTest {
        val root = Files.createTempDirectory("budget").toFile()
        try {
            repeat(3) { root.resolve("f$it").writeBytes(ByteArray(1)) }
            assertNull(DirectoryStorageBudget(listOf(root), maxFiles = 2).usedBytes())
        } finally {
            repeat(3) { root.resolve("f$it").delete() }
            root.delete()
        }
    }

    // ---- File names --------------------------------------------------------------------------

    @Test
    fun onlyPlainFileNamesAreDeleted() {
        assertTrue(RetentionExecutor.isPlainFileName("slice-1.qmdl"))
        for (bad in listOf("", ".", "..", "a/b", "..\\x", "a\nb", "a\u0000b")) {
            assertFalse(RetentionExecutor.isPlainFileName(bad), bad)
        }
    }
}
