package dev.nightjar.mast.ui.design.chart

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.chart.core.ChartLegend
import dev.nightjar.mast.ui.design.chart.core.LegendItem
import dev.nightjar.mast.ui.design.chart.core.LegendSwatch
import dev.nightjar.mast.ui.design.chart.incident.MessageSequence
import dev.nightjar.mast.ui.design.chart.incident.WindowLadder
import dev.nightjar.mast.ui.design.chart.radio.CarrierBar
import dev.nightjar.mast.ui.design.chart.radio.NeighbourRows
import dev.nightjar.mast.ui.design.chart.radio.SignalBars
import dev.nightjar.mast.ui.design.chart.radio.SignalHistory
import dev.nightjar.mast.ui.design.chart.time.AttackExampleStrip
import dev.nightjar.mast.ui.design.chart.time.CoverageBars
import dev.nightjar.mast.ui.design.chart.time.DayLadder
import dev.nightjar.mast.ui.design.chart.time.DayRows
import dev.nightjar.mast.ui.design.chart.time.CountBars
import dev.nightjar.mast.ui.design.chart.time.CountBarsLook
import dev.nightjar.mast.ui.design.chart.time.RateBins
import dev.nightjar.mast.ui.design.chart.time.ReplayWeek
import dev.nightjar.mast.ui.design.chart.time.RestartWeek
import dev.nightjar.mast.ui.design.chart.time.MonthCalendar
import dev.nightjar.mast.ui.design.chart.time.NetworkShareKey
import dev.nightjar.mast.ui.design.chart.time.ScheduleWeekBars
import dev.nightjar.mast.ui.design.chart.time.UseStrip
import dev.nightjar.mast.ui.design.chart.time.protectionLevelLegend
import dev.nightjar.mast.ui.design.chart.tower.MiniMap
import dev.nightjar.mast.ui.design.chart.tower.TrustResult
import dev.nightjar.mast.ui.design.chart.tower.TrustStage
import dev.nightjar.mast.ui.design.chart.tower.TrustStrip
import dev.nightjar.mast.ui.design.chart.tower.TrustStripData
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Gallery goldens of the charts of the frozen design language, each inside a card, dark and light.
 * The data is fixed in [KitChartFixtures]. A chart with an incident carries the one mark of its
 * screen, so each shot passes the colour budget.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1200dp-xxhdpi")
class KitChartScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    @Composable
    private fun Card(content: @Composable () -> Unit) {
        Box(Modifier.padding(NjMastTheme.spacing.screenSide)) {
            Box(
                Modifier
                    .background(NjMastTheme.colors.surface1, NjMastTheme.shapes.card)
                    .padding(16.dp),
            ) { content() }
        }
    }

    private fun shot(name: String, chart: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = null) { Card { chart() } }

    @Composable
    private fun IncidentKey() {
        val colors = NjMastTheme.colors
        ChartLegend(
            listOf(
                LegendItem("Threat", LegendSwatch.Dot(colors.chartMark)),
                LegendItem("Suspicious", LegendSwatch.Ring(colors.chartMark)),
                LegendItem("NightJar change", LegendSwatch.Tick(colors.primary)),
            ),
        )
    }

    @Test fun signalBars() = shot("kit_signal_bars") { SignalBars(KitChartFixtures.signalBars) }

    @Test fun signalHistory() = shot("kit_signal_history") { SignalHistory(KitChartFixtures.signalHistory) }

    @Test fun dayRows() = shot("kit_day_rows") { DayRows(KitChartFixtures.dayRows) }

    @Test fun dayRowsWithKey() = shot("kit_day_rows_key") {
        androidx.compose.foundation.layout.Column {
            NetworkShareKey(KitChartFixtures.networkShare)
            DayRows(KitChartFixtures.dayRows, Modifier.padding(top = 12.dp))
            IncidentKey()
        }
    }

    @Test fun dayLadder() = shot("kit_day_ladder") { DayLadder(KitChartFixtures.dayLadder) }

    @Test fun networkShareKey() = shot("kit_network_share_key") { NetworkShareKey(KitChartFixtures.networkShare) }

    @Test fun networkShareBar() = shot("kit_network_share_bar") {
        androidx.compose.foundation.layout.Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
            NetworkShareKey(KitChartFixtures.networkShare)
            dev.nightjar.mast.ui.design.chart.time.NetworkShareBar(KitChartFixtures.networkShare)
        }
    }

    @Test fun monthCalendar() = shot("kit_month_calendar") { MonthCalendar(KitChartFixtures.month) }

    @Test fun rateBins() = shot("kit_rate_bins") { RateBins(KitChartFixtures.rateBins) }

    @Test fun countBarsCompact() = shot("kit_count_bars_compact") { CountBars(KitChartFixtures.countBars) }

    @Test fun countBarsPerDay() = shot("kit_count_bars_per_day") {
        CountBars(KitChartFixtures.countBars, look = CountBarsLook.PerDay, height = 64.dp)
    }

    @Test fun windowLadder() = shot("kit_window_ladder") { WindowLadder(KitChartFixtures.windowLadder) }

    @Test fun messageSequence() = shot("kit_message_sequence") { MessageSequence(KitChartFixtures.messageSequence) }

    @Test fun neighbourRows() = shot("kit_neighbour_rows") { NeighbourRows(KitChartFixtures.neighbourRows) }

    @Test fun carrierBar() = shot("kit_carrier_bar") { CarrierBar(KitChartFixtures.carriers) }

    @Test fun restartWeek() = shot("kit_restart_week") { RestartWeek(KitChartFixtures.restartWeek) }

    @Test fun replayWeek() = shot("kit_replay_week") { ReplayWeek(KitChartFixtures.replayWeek) }

    @Test fun useStrip() = shot("kit_use_strip") { UseStrip(KitChartFixtures.useStrip) }

    @Test fun coverageBars() = shot("kit_coverage_bars") { CoverageBars(KitChartFixtures.coverage) }

    @Test fun trustStrip() = shot("kit_trust_strip") {
        TrustStrip(
            TrustStripData(
                mapOf(
                    TrustStage.SeenBefore to TrustResult.Passed,
                    TrustStage.Distance to TrustResult.NotMeasured,
                    TrustStage.Band to TrustResult.Passed,
                    TrustStage.Neighbours to TrustResult.Failed,
                    TrustStage.Encryption to TrustResult.Passed,
                ),
            ),
        )
    }

    @Test fun miniMap() = shot("kit_mini_map") { MiniMap(KitChartFixtures.miniMap) }

    @Test fun scheduleWeekBars() = shot("kit_schedule_week_bars") {
        androidx.compose.foundation.layout.Column {
            ScheduleWeekBars(KitChartFixtures.scheduleWeek)
            ChartLegend(protectionLevelLegend { it.name }, Modifier.padding(top = 12.dp))
        }
    }

    @Test fun attackExampleStrip() = shot("kit_attack_example_strip") { AttackExampleStrip(KitChartFixtures.attackExample) }
}
