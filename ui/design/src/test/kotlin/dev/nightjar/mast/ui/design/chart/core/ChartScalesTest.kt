package dev.nightjar.mast.ui.design.chart.core

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

/** Linear, time and band scales map data to pixels, and tick values are round numbers. */
class ChartScalesTest {

    // Linear scale.

    @Test
    fun linearScaleMapsDomainEndsToRangeEnds() {
        val scale = LinearScale(domainStart = 0.0, domainEnd = 10.0, rangeStart = 0f, rangeEnd = 200f)
        assertThat(scale.map(0.0)).isEqualTo(0f)
        assertThat(scale.map(10.0)).isEqualTo(200f)
        assertThat(scale.map(2.5)).isWithin(TOLERANCE).of(50f)
    }

    @Test
    fun linearScaleRunsBackwardsForAYAxis() {
        // Bottom pixel 100 for the minimum, top pixel 0 for the maximum.
        val scale = LinearScale(domainStart = -120.0, domainEnd = -60.0, rangeStart = 100f, rangeEnd = 0f)
        assertThat(scale.map(-120.0)).isEqualTo(100f)
        assertThat(scale.map(-60.0)).isEqualTo(0f)
        assertThat(scale.map(-90.0)).isWithin(TOLERANCE).of(50f)
    }

    @Test
    fun linearScaleInvertIsTheInverseOfMap() {
        val scale = LinearScale(domainStart = 1.0, domainEnd = 9.0, rangeStart = 20f, rangeEnd = 180f)
        for (value in listOf(1.0, 2.0, 4.5, 9.0)) {
            assertThat(scale.invert(scale.map(value))).isWithin(1e-4).of(value)
        }
    }

    @Test
    fun linearScaleClampsWhenAsked() {
        val scale = LinearScale(domainStart = 0.0, domainEnd = 10.0, rangeStart = 0f, rangeEnd = 100f)
        assertThat(scale.map(20.0)).isEqualTo(200f)
        assertThat(scale.mapClamped(20.0)).isEqualTo(100f)
        assertThat(scale.mapClamped(-5.0)).isEqualTo(0f)
    }

    @Test
    fun linearScaleWithEmptyDomainMapsToTheMiddle() {
        val scale = LinearScale(domainStart = 3.0, domainEnd = 3.0, rangeStart = 0f, rangeEnd = 80f)
        assertThat(scale.map(3.0)).isEqualTo(40f)
        assertThat(scale.map(100.0)).isEqualTo(40f)
    }

    @Test
    fun linearScaleRejectsNonFiniteDomain() {
        assertThrows(IllegalArgumentException::class.java) {
            LinearScale(domainStart = 0.0, domainEnd = Double.NaN, rangeStart = 0f, rangeEnd = 1f)
        }
    }

    // Nice ticks.

    @Test
    fun niceTicksForZeroToTenAreEveryTwo() {
        assertThat(niceTicks(0.0, 10.0, 5)).containsExactly(0.0, 2.0, 4.0, 6.0, 8.0, 10.0).inOrder()
    }

    @Test
    fun niceTicksForRateBandUseWholeNumbers() {
        // Pages per 15 minutes: 0 to 9.
        assertThat(niceTicks(0.0, 9.0, 4)).containsExactly(0.0, 2.0, 4.0, 6.0, 8.0).inOrder()
    }

    @Test
    fun niceTicksForSignalLevelsStayInsideTheDomain() {
        val ticks = niceTicks(-125.0, -65.0, 4)
        assertThat(ticks).containsExactly(-120.0, -100.0, -80.0).inOrder()
    }

    @Test
    fun niceTicksForSmallStepsAreExactDecimals() {
        val ticks = niceTicks(0.0, 1.0, 10)
        assertThat(ticks).hasSize(11)
        assertThat(ticks[3]).isEqualTo(0.3)
        assertThat(ticks[7]).isEqualTo(0.7)
    }

    @Test
    fun floatErrorAtTheDomainStartKeepsTheFirstTick() {
        // 0.1 + 0.2 is 0.30000000000000004. Times 10 that is 3.0000000000000004, just past tick 3.
        val ticks = niceTicks(0.1 + 0.2, 1.0, 7)
        assertThat(ticks.first()).isEqualTo(0.3)
        assertThat(ticks.last()).isEqualTo(1.0)
    }

    @Test
    fun floatErrorAtTheDomainEndKeepsTheLastTick() {
        // 2.9999999999999996 is one unit in the last place below 3, so tick 3 must stay.
        val ticks = niceTicks(0.0, 2.9999999999999996, 3)
        assertThat(ticks).containsExactly(0.0, 1.0, 2.0, 3.0).inOrder()
    }

    @Test
    fun floatErrorAtAWholeNumberStartKeepsTheFirstTick() {
        // Step 1 over 3 to 9. The start is one unit in the last place above 3, so tick 3 must stay.
        val ticks = niceTicks(3.0000000000000004, 9.0, 6)
        assertThat(ticks).containsExactly(3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0).inOrder()
    }

    @Test
    fun niceTicksAcceptAReversedDomain() {
        assertThat(niceTicks(10.0, 0.0, 5)).isEqualTo(niceTicks(0.0, 10.0, 5))
    }

    @Test
    fun niceTicksForAnEmptyDomainOrNoTargetAreTrivial() {
        assertThat(niceTicks(4.0, 4.0, 5)).containsExactly(4.0)
        assertThat(niceTicks(0.0, 10.0, 0)).isEmpty()
    }

    @Test
    fun niceStepIsOneTwoOrFiveTimesAPowerOfTen() {
        assertThat(niceStep(100.0, 10)).isEqualTo(10.0)
        assertThat(niceStep(100.0, 5)).isEqualTo(20.0)
        assertThat(niceStep(100.0, 2)).isEqualTo(50.0)
        assertThat(niceStep(60.0, 4)).isEqualTo(20.0)
    }

    @Test
    fun linearScaleTicksUseNiceTicks() {
        val scale = LinearScale(domainStart = 0.0, domainEnd = 10.0, rangeStart = 0f, rangeEnd = 100f)
        assertThat(scale.ticks(5)).isEqualTo(niceTicks(0.0, 10.0, 5))
    }

    // Time scale.

    @Test
    fun timeScaleMapsADayOntoTheWidth() {
        val scale = TimeScale(startMillis = 0L, endMillis = DAY_MILLIS, rangeStart = 0f, rangeEnd = 1440f)
        assertThat(scale.map(0L)).isEqualTo(0f)
        assertThat(scale.map(DAY_MILLIS)).isEqualTo(1440f)
        // 14:02 is minute 842.
        assertThat(scale.map(842L * MINUTE_MILLIS)).isWithin(TOLERANCE).of(842f)
    }

    @Test
    fun timeScaleInvertReturnsTheInstant() {
        val scale = TimeScale(startMillis = 1_000L, endMillis = 1_000L + DAY_MILLIS, rangeStart = 16f, rangeEnd = 376f)
        val instant = 1_000L + 6 * HOUR_MILLIS
        assertThat(scale.invert(scale.map(instant))).isWithin(MINUTE_MILLIS).of(instant)
    }

    @Test
    fun timeScaleClampsAndMeasuresWidth() {
        val scale = TimeScale(startMillis = 0L, endMillis = HOUR_MILLIS, rangeStart = 0f, rangeEnd = 60f)
        assertThat(scale.mapClamped(2 * HOUR_MILLIS)).isEqualTo(60f)
        assertThat(scale.width(10 * MINUTE_MILLIS, 25 * MINUTE_MILLIS)).isWithin(TOLERANCE).of(15f)
        assertThat(scale.width(25 * MINUTE_MILLIS, 10 * MINUTE_MILLIS)).isWithin(TOLERANCE).of(15f)
    }

    @Test
    fun timeScaleRejectsAWindowThatEndsBeforeItStarts() {
        assertThrows(IllegalArgumentException::class.java) {
            TimeScale(startMillis = 10L, endMillis = 5L, rangeStart = 0f, rangeEnd = 1f)
        }
    }

    // Band scale.

    @Test
    fun bandScaleWithoutPaddingSplitsTheRangeEvenly() {
        // Two SIM lanes in 40 px.
        val scale = BandScale(count = 2, rangeStart = 0f, rangeEnd = 40f)
        assertThat(scale.bandwidth).isEqualTo(20f)
        assertThat(scale.start(0)).isEqualTo(0f)
        assertThat(scale.start(1)).isEqualTo(20f)
        assertThat(scale.center(1)).isEqualTo(30f)
    }

    @Test
    fun bandScaleWithPaddingLeavesGaps() {
        // Seven day columns, a quarter step between columns, half a step at each end.
        val scale = BandScale(count = 7, rangeStart = 0f, rangeEnd = 300f, paddingInner = 0.25f, paddingOuter = 0.5f)
        val step = 300f / (7 - 0.25f + 1f)
        assertThat(scale.step).isWithin(TOLERANCE).of(step)
        assertThat(scale.bandwidth).isWithin(TOLERANCE).of(step * 0.75f)
        assertThat(scale.start(0)).isWithin(TOLERANCE).of(step * 0.5f)
        // The last band ends half a step before the range end.
        assertThat(scale.start(6) + scale.bandwidth).isWithin(TOLERANCE).of(300f - step * 0.5f)
    }

    @Test
    fun bandScaleRejectsAnIndexOutsideTheBands() {
        val scale = BandScale(count = 4, rangeStart = 0f, rangeEnd = 100f)
        assertThrows(IllegalArgumentException::class.java) { scale.start(4) }
        assertThrows(IllegalArgumentException::class.java) { scale.start(-1) }
    }

    @Test
    fun emptyBandScaleHasNoWidth() {
        val scale = BandScale(count = 0, rangeStart = 0f, rangeEnd = 100f)
        assertThat(scale.step).isEqualTo(0f)
        assertThat(scale.bandwidth).isEqualTo(0f)
    }

    private companion object {
        const val TOLERANCE = 1e-3f
        const val MINUTE_MILLIS = 60_000L
        const val HOUR_MILLIS = 60 * MINUTE_MILLIS
        const val DAY_MILLIS = 24 * HOUR_MILLIS
    }
}
