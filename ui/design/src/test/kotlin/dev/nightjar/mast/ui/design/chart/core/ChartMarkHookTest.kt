package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.ui.graphics.Color
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.njColorsFor
import org.junit.Test

/**
 * The severity hues reach a chart only through the chart mark hook, at most once per chart instance,
 * and the network ramp never uses a severity hue.
 */
class ChartMarkHookTest {

    private val palettes: List<NjColors> = listOf(njColorsFor(dark = true), njColorsFor(dark = false))

    private fun NjColors.severityHues(): Set<Color> = setOf(verdictOk, verdictWarn, verdictBad, chartMark)

    // Selection.

    @Test
    fun theMostSevereElementGetsTheMark() {
        val levels = listOf(null, ChartMarkLevel.Warn, ChartMarkLevel.Bad, ChartMarkLevel.Warn)
        assertThat(selectChartMark(levels) { it }).isEqualTo(ChartMarkSelection(2, ChartMarkLevel.Bad))
    }

    @Test
    fun theFirstOfEquallySevereElementsGetsTheMark() {
        val levels = listOf(ChartMarkLevel.Warn, null, ChartMarkLevel.Warn)
        assertThat(selectChartMark(levels) { it }).isEqualTo(ChartMarkSelection(0, ChartMarkLevel.Warn))
    }

    @Test
    fun aChartWithoutSeverityHasNoMark() {
        assertThat(selectChartMark(listOf<ChartMarkLevel?>(null, null)) { it }).isNull()
        assertThat(selectChartMark(emptyList<ChartMarkLevel?>()) { it }).isNull()
    }

    // At most one mark per chart instance.

    @Test
    fun onlyTheSelectedElementGetsTheMarkColour() {
        val colors = njColorsFor(dark = true)
        val neutral = colors.chartNeutral
        // Out-of-band bins at 2 and 3. Only one of them gets the mark.
        val bins = listOf(null, null, ChartMarkLevel.Bad, ChartMarkLevel.Bad, null)
        val marks = chartMarkColors(selectChartMark(bins) { it }, colors, DefaultChartMarkHook)
        val drawn = bins.indices.map { marks.colorFor(it, neutral) }
        assertThat(drawn.count { it in colors.severityHues() }).isEqualTo(1)
        assertThat(drawn[2]).isEqualTo(colors.chartMark)
        assertThat(marks.isMarked(2)).isTrue()
        assertThat(marks.isMarked(3)).isFalse()
    }

    @Test
    fun noSelectionMeansEveryElementIsNeutral() {
        val colors = njColorsFor(dark = true)
        val marks = chartMarkColors(null, colors, DefaultChartMarkHook)
        assertThat((0 until 10).map { marks.colorFor(it, colors.chartNeutral) }.toSet())
            .containsExactly(colors.chartNeutral)
        assertThat(marks.selection).isNull()
    }

    @Test
    fun defaultHookGivesBothLevelsTheChartMarkToken() {
        for (colors in palettes) {
            assertThat(DefaultChartMarkHook.colorFor(ChartMarkLevel.Warn, colors)).isEqualTo(colors.chartMark)
            assertThat(DefaultChartMarkHook.colorFor(ChartMarkLevel.Bad, colors)).isEqualTo(colors.chartMark)
        }
    }

    @Test
    fun aReplacementHookDecidesTheMarkColour() {
        // The colour-budget check replaces the hook. Charts then get its colour, not a hue of their own.
        val colors = njColorsFor(dark = true)
        val hook = ChartMarkHook { _, palette -> palette.primary }
        val marks = chartMarkColors(ChartMarkSelection(0, ChartMarkLevel.Bad), colors, hook)
        assertThat(marks.colorFor(0, colors.chartNeutral)).isEqualTo(colors.primary)
    }

    // Network ramp.

    @Test
    fun networkRampNeverUsesASeverityHue() {
        for (colors in palettes) {
            for (type in ChartNetworkType.entries) {
                assertThat(colors.networkRampColor(type)).isNotIn(colors.severityHues())
            }
        }
    }

    @Test
    fun networkRampGivesEachTypeItsOwnToken() {
        val colors = njColorsFor(dark = true)
        assertThat(colors.networkRampColor(ChartNetworkType.FiveG)).isEqualTo(colors.net5G)
        assertThat(colors.networkRampColor(ChartNetworkType.FourG)).isEqualTo(colors.net4G)
        assertThat(colors.networkRampColor(ChartNetworkType.ThreeG)).isEqualTo(colors.net3G)
        assertThat(colors.networkRampColor(ChartNetworkType.TwoG)).isEqualTo(colors.net2G)
        assertThat(ChartNetworkType.entries.map { colors.networkRampColor(it) }.toSet()).hasSize(4)
    }
}
