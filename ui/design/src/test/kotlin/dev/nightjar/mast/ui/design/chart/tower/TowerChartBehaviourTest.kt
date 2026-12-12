package dev.nightjar.mast.ui.design.chart.tower

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.budget.recorder.ColourBudgetRecording
import dev.nightjar.mast.ui.design.budget.recorder.RecordColourBudget
import dev.nightjar.mast.ui.design.component.protect.CellPin
import dev.nightjar.mast.ui.design.component.protect.CellPinShape
import dev.nightjar.mast.ui.design.component.protect.TowerPin
import dev.nightjar.mast.ui.design.component.protect.TowerPinKind
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The tower charts in a composition: each is one TalkBack element with its summary, and an alert pin is
 * the one chart mark of its map under the colour budget.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TowerChartBehaviourTest {
    @get:Rule
    val compose = createComposeRule()

    private val res get() = RuntimeEnvironment.getApplication().resources

    private fun record(content: @Composable () -> Unit): ColourBudgetRecording {
        val recording = ColourBudgetRecording()
        compose.setContent { NjMastTheme { RecordColourBudget(recording) { Column { content() } } } }
        compose.waitForIdle()
        return recording
    }

    @Composable
    private fun MapUnderTest(data: TowerMapData) {
        TowerMap(data, TowerFixtures.camera, Modifier.size(390.dp, 732.dp))
    }

    // TalkBack

    @Test
    fun eachChartExposesItsSummary() {
        compose.setContent {
            NjMastTheme {
                Column {
                    TowerMap(TowerFixtures.map, TowerFixtures.camera, Modifier.size(390.dp, 400.dp))
                    TrustStrip(TowerFixtures.trust)
                }
            }
        }
        compose.onNodeWithContentDescription(towerMapSummary(TowerFixtures.map, res)).assertExists()
        compose.onNodeWithContentDescription(trustStripSummary(TowerFixtures.trust, res)).assertExists()
    }

    @Test
    fun theBaseMapSlotGetsTheSameCamera() {
        var seen: MapCamera? = null
        val source = object : MapTileSource {
            @Composable
            override fun BaseMap(camera: MapCamera, modifier: Modifier) {
                seen = camera
            }
        }
        compose.setContent {
            NjMastTheme { TowerMap(TowerFixtures.map, TowerFixtures.camera, Modifier.size(200.dp), source) }
        }
        compose.waitForIdle()
        assertThat(seen).isEqualTo(TowerFixtures.camera)
    }

    // Colour budget

    @Test
    fun aMapWithOneAlertPinKeepsTheBudget() {
        val recording = record { MapUnderTest(TowerFixtures.alertMap) }
        val counts = recording.counts()
        assertThat(counts.chartMarksPerChart).containsExactly(1)
        assertThat(counts.other).isEqualTo(0)
        assertThat(counts.topMarks).isEqualTo(0)
        recording.assertColourBudget()
    }

    @Test
    fun aMapWithoutAlertsUsesNoSeverityColour() {
        val recording = record { MapUnderTest(TowerFixtures.map) }
        assertThat(recording.recordedCount).isEqualTo(0)
    }

    @Test
    fun aMapWithTwoAlertTowersKeepsTheBudget() {
        val second = MapTower(TowerFixtures.at(-100.0, 0.0), TowerPinKind.Alert, name = "Second alert tower")
        val data = TowerFixtures.alertMap.copy(towers = TowerFixtures.alertMap.towers + second)
        val recording = record { MapUnderTest(data) }
        // Only the chosen alert pin carries the severity glyph; the other has a neutral glyph and a label.
        assertThat(recording.counts().chartMarksPerChart).containsExactly(1)
        assertThat(recording.counts().other).isEqualTo(0)
        recording.assertColourBudget()
        // The summary still lists every alert tower.
        val summary = towerMapSummary(data, res)
        assertThat(summary).contains("Second alert tower is linked to an alert")
        assertThat(Regex("linked to an alert").findAll(summary).count()).isEqualTo(2)
    }

    @Test
    fun anUntrustedCellPinCountsAsAChartMark() {
        val recording = record { CellPin(CellPinShape.Untrusted) }
        assertThat(recording.counts().chartMarksPerChart).containsExactly(1)
        assertThat(recording.counts().other).isEqualTo(0)
        recording.assertColourBudget()
    }

    @Test
    fun anAlertTowerPinIsNeutral() {
        // An incident cell draws a neutral rounded square; only an untrusted cell carries the mark hue.
        val recording = record { TowerPin(TowerPinKind.Alert) }
        assertThat(recording.recordedCount).isEqualTo(0)
    }

    @Test
    fun trustStripUsesNoSeverityColour() {
        val recording = record {
            TrustStrip(TowerFixtures.trust)
        }
        assertThat(recording.recordedCount).isEqualTo(0)
    }
}
