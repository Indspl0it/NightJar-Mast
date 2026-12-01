package dev.nightjar.mast.ui.design.chart.time

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import java.time.LocalDate
import org.junit.Assert.assertThrows
import org.junit.Test

class BarSeriesTest {
    private fun geo(bars: List<BarSpec>, rtl: Boolean = false) =
        barSeriesGeometry(bars, width = 100f, height = 50f, gap = 2f, minFill = 2f, markRadius = 6f, rtl = rtl)

    @Test
    fun barsShareTheWidthAndKeepTheGap() {
        val g = geo(List(5) { BarSpec(0.5f) })
        assertThat(g).hasSize(5)
        assertThat(g.first().slot.left).isEqualTo(0f)
        assertThat(g.last().slot.right).isWithin(0.01f).of(100f)
        assertThat(g[1].slot.left - g[0].slot.right).isWithin(0.01f).of(2f)
    }

    @Test
    fun heightFollowsTheFixedScaleAndHasAMinimum() {
        val g = geo(listOf(BarSpec(1f), BarSpec(0.5f), BarSpec(0.001f), BarSpec(0f)))
        assertThat(g[0].fill!!.height).isEqualTo(50f)
        assertThat(g[1].fill!!.height).isEqualTo(25f)
        assertThat(g[2].fill!!.height).isEqualTo(2f)
        assertThat(g[3].fill).isNull()
        assertThat(g[3].stub).isNotNull()
    }

    @Test
    fun noDataIsAHatchedSlotAndValuesAreClamped() {
        val g = geo(listOf(BarSpec(null), BarSpec(7f), BarSpec(-3f)))
        assertThat(g[0].hatch).isEqualTo(g[0].slot)
        assertThat(g[0].fill).isNull()
        assertThat(g[1].fill!!.height).isEqualTo(50f)
        assertThat(g[2].fill).isNull()
    }

    @Test
    fun unseenShareIsACapOnTheBar() {
        val g = geo(listOf(BarSpec(1f, unseen = 0.3f)))
        assertThat(g[0].hatch!!.height).isWithin(0.01f).of(15f)
        assertThat(g[0].fill!!.top).isWithin(0.01f).of(g[0].hatch!!.bottom)
        assertThat(g[0].fill!!.height).isWithin(0.01f).of(35f)
    }

    @Test
    fun marksStayInsideTheChartAboveTheirBar() {
        val g = geo(listOf(BarSpec(1f, mark = ChartMarkLevel.Bad), BarSpec(0.2f, mark = ChartMarkLevel.Warn), BarSpec(0.2f)))
        assertThat(g[0].markAt!!.y).isEqualTo(6f)
        assertThat(g[1].markAt!!.y).isWithin(0.01f).of(40f - 6f)
        assertThat(g[2].markAt).isNull()
    }

    @Test
    fun rightToLeftReversesTheOrder() {
        val ltr = geo(listOf(BarSpec(1f), BarSpec(0.5f)))
        val rtl = geo(listOf(BarSpec(1f), BarSpec(0.5f)), rtl = true)
        assertThat(rtl[0].slot.left).isEqualTo(ltr[1].slot.left)
    }

    @Test
    fun emptyOrZeroWidthGivesNothing() {
        assertThat(geo(emptyList())).isEmpty()
        assertThat(barSeriesGeometry(listOf(BarSpec(1f)), 0f, 10f, 2f, 2f, 6f)).isEmpty()
    }

    @Test
    fun useStripAlwaysHasFourteenDaysEndingOnTheLastDay() {
        val last = LocalDate.of(2026, 11, 30)
        val days = useStripDays(
            UseStripData(
                last,
                listOf(
                    UseDay(last, 3_600_000L),
                    UseDay(last, 7_200_000L),
                    UseDay(last.minusDays(20), 1L),
                    UseDay(last.minusDays(13), 5L),
                ),
            ),
        )
        assertThat(days).hasSize(14)
        assertThat(days.last().usedMillis).isEqualTo(7_200_000L)
        assertThat(days.first().date).isEqualTo(last.minusDays(13))
        assertThat(days.first().usedMillis).isEqualTo(5L)
        assertThat(days[3].usedMillis).isNull()
    }

    @Test
    fun useShareUsesTwentyFourHours() {
        assertThat(useShare(12L * 3_600_000L)).isEqualTo(0.5f)
        assertThat(useShare(48L * 3_600_000L)).isEqualTo(1f)
        assertThrows(IllegalArgumentException::class.java) { UseDay(LocalDate.of(2026, 1, 1), -1L) }
    }

    @Test
    fun coverageHasSevenDaysAndOnlyAFullDayReadsHundred() {
        val last = LocalDate.of(2026, 11, 30)
        val days = coverageBarDays(CoverageBarsData(last, listOf(CoverageBarDay(last, 1f))))
        assertThat(days).hasSize(7)
        assertThat(days.last().seenShare).isEqualTo(1f)
        assertThat(days.first().seenShare).isNull()
        assertThat(coveragePercent(1f)).isEqualTo(100)
        assertThat(coveragePercent(0.999f)).isEqualTo(99)
        assertThat(coveragePercent(0.964f)).isEqualTo(96)
        assertThat(coveragePercent(0f)).isEqualTo(0)
        assertThrows(IllegalArgumentException::class.java) { CoverageBarDay(last, 1.5f) }
    }

    @Test
    fun aSmallUnseenShareStillShowsAtLeastTheMinimumCap() {
        val g = barSeriesGeometry(listOf(BarSpec(1f, unseen = 0.01f)), 100f, 50f, 2f, 2f, 6f, minHatch = 3f)
        assertThat(g[0].hatch!!.height).isEqualTo(3f)
        assertThat(g[0].fill!!.height).isEqualTo(47f)
    }

    @Test
    fun aZeroBarIsAStubOfTheGivenHeight() {
        val g = barSeriesGeometry(listOf(BarSpec(0f)), 100f, 50f, 2f, 2f, 6f, stubHeight = 3f)
        assertThat(g[0].stub!!.height).isEqualTo(3f)
        assertThat(g[0].fill).isNull()
    }

    @Test
    fun countBarsScaleIsTheLargestCountAndAtLeastOne() {
        assertThat(countBarsScaleMax(CountBarsData(listOf(0, 4, 2)))).isEqualTo(4)
        assertThat(countBarsScaleMax(CountBarsData(emptyList()))).isEqualTo(1)
        assertThat(countBarsScaleMax(CountBarsData(listOf(0, 0)))).isEqualTo(1)
        assertThrows(IllegalArgumentException::class.java) { CountBarsData(listOf(1, -1)) }
    }

    @Test
    fun rateBinsNeedEightBinsPerDayAndAValidUsualRange() {
        val labels = listOf("Tue", "Wed")
        val ok = RateBinsData(labels, List(16) { 0 }, usualLow = 0, usualHigh = 1)
        assertThat(rateBinsScaleMax(ok)).isEqualTo(1)
        assertThat(rateBinsScaleMax(RateBinsData(labels, List(16) { if (it == 3) 9 else 0 }, 0, 2))).isEqualTo(9)
        assertThrows(IllegalArgumentException::class.java) { RateBinsData(labels, List(15) { 0 }, 0, 1) }
        assertThrows(IllegalArgumentException::class.java) { RateBinsData(labels, List(16) { 0 }, 3, 1) }
    }
}
