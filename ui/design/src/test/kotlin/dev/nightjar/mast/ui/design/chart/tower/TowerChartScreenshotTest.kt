package dev.nightjar.mast.ui.design.chart.tower

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the tower charts in the shared matrix (dark and light). The map goldens draw the overlay on an
 * empty base map ([EmptyMapTileSource]) over the screen background, at the design Map size. The tower card
 * goldens use a 326 dp card as in the mockups. The charts have no animation, so the design goldens are also the reduced-
 * motion goldens. Extra goldens cover unknown data.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h900dp-xxhdpi")
class TowerChartScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun mapShot(name: String, data: TowerMapData) =
        screenshots.njScreenshot(name, height = 732.dp) {
            TowerMap(
                data = data,
                camera = TowerFixtures.camera,
                modifier = Modifier.fillMaxSize(),
                baseMap = EmptyMapTileSource,
            )
        }

    private fun cardShot(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = null) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .background(NjMastTheme.colors.surface1, NjMastTheme.shapes.card)
                    .padding(16.dp)
                    .width(326.dp),
            ) { content() }
        }

    // Design crops.

    @Test
    fun towerMapReference() = mapShot("tower_map_reference", TowerFixtures.map)

    @Test
    fun trustStripReference() = cardShot("trust_strip_reference") { TrustStrip(TowerFixtures.trust) }

    // Incident tower card: alert pin, focus line and timing ring.

    @Test
    fun towerMapAlert() = mapShot("tower_map_alert", TowerFixtures.alertMap)

    // Unknown data.

    @Test
    fun towerMapNoLocation() = mapShot("tower_map_no_location", TowerFixtures.noLocationMap)

    @Test
    fun trustStripNotMeasured() = cardShot("trust_strip_not_measured") {
        TrustStrip(TrustStripData(mapOf(TrustStage.Band to TrustResult.Passed)))
    }
}
