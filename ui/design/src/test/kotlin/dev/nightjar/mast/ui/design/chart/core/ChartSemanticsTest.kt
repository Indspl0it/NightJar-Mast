package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Every chart exposes one TalkBack summary sentence, and every legend entry has a text label. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChartSemanticsTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun chartCanvasExposesItsSummarySentence() {
        val summary = "Today: SIM 1 on 5G except a 2G drop at 14:02"
        compose.setContent {
            NjMastTheme {
                ChartCanvas(summary = summary, modifier = Modifier.size(200.dp, 40.dp)) { }
            }
        }
        compose.onNodeWithContentDescription(summary).assertExists()
    }

    @Test
    fun chartSummaryHidesTheTextInsideTheChart() {
        // TalkBack reads the sentence once. Axis labels inside the chart are not read again.
        compose.setContent {
            NjMastTheme {
                Box(Modifier.chartSummary("Blocks per day: one on Saturday")) {
                    Text("S")
                }
            }
        }
        compose.onNodeWithContentDescription("Blocks per day: one on Saturday").assertExists()
        compose.onAllNodesWithText("S").assertCountEquals(0)
    }

    @Test
    fun aDecorativeChartHasNoSemantics() {
        compose.setContent {
            NjMastTheme {
                Box(Modifier.decorativeChart()) {
                    Text("sparkline")
                }
            }
        }
        compose.onAllNodesWithText("sparkline").assertCountEquals(0)
    }

    @Test
    fun aBlankSummaryIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { Modifier.chartSummary(" ") }
    }

    @Test
    fun legendShowsALabelForEveryEntryIncludingUnknown() {
        compose.setContent {
            NjMastTheme {
                val colors = NjMastTheme.colors
                ChartLegend(
                    listOf(
                        LegendItem("5G", LegendSwatch.Fill(colors.net5G)),
                        LegendItem("Threshold", LegendSwatch.Stroke(colors.text3, dashed = true)),
                        unknownLegendItem("Unknown on this phone"),
                    ),
                )
            }
        }
        compose.onNodeWithText("5G").assertExists()
        compose.onNodeWithText("Threshold").assertExists()
        compose.onNodeWithText("Unknown on this phone").assertExists()
    }

    @Test
    fun networkRampLegendUsesTheRampColours() {
        var items: List<LegendItem> = emptyList()
        var expected: List<LegendSwatch> = emptyList()
        compose.setContent {
            NjMastTheme {
                val colors = NjMastTheme.colors
                items = networkRampLegend(
                    listOf(ChartNetworkType.FiveG, ChartNetworkType.FourG, ChartNetworkType.TwoG),
                ) { it.name }
                expected = listOf(
                    LegendSwatch.Fill(colors.net5G),
                    LegendSwatch.Fill(colors.net4G),
                    LegendSwatch.Fill(colors.net2G),
                )
            }
        }
        compose.waitForIdle()
        assertThat(items.map { it.swatch }).isEqualTo(expected)
        assertThat(items.map { it.label }).containsExactly("FiveG", "FourG", "TwoG").inOrder()
    }

    @Test
    fun anUnknownLegendEntryUsesTheHatchSwatch() {
        assertThat(unknownLegendItem("Unknown on this phone").swatch)
            .isEqualTo(LegendSwatch.Hatched)
    }

    @Test
    fun aLegendEntryNeedsALabel() {
        assertThrows(IllegalArgumentException::class.java) {
            LegendItem("", LegendSwatch.Hatched)
        }
    }
}
