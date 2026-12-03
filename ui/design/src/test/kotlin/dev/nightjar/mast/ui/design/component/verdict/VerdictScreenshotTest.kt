package dev.nightjar.mast.ui.design.component.verdict

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of every verdict and status component at the 390 dp design width in the shared matrix (dark and
 * light). Reviewers compare the dark goldens with the matching crops of the design Status, Status-Clear,
 * Incident and Health reference renders.
 *
 * Recorded differences from the mockups: the encryption lock and the health dot use neutral or primary colours (the mockups
 * draw them in the ok hue), so the hero stays the one severity mark of the screen.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1600dp-xxhdpi")
class VerdictScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    @Test
    fun heroAttack() = shot("verdict_hero_attack") { GoldenHeroAttack() }

    @Test
    fun heroAllClear() = shot("verdict_hero_clear") { GoldenHeroClear() }

    @Test
    fun heroNotLive() = shot("verdict_hero_not_live") { GoldenHeroNotLive() }

    @Test
    fun verdictTags() = shot("verdict_tags") { GoldenTags() }

    @Test
    fun checkListAttack() = shot("verdict_checks_attack") { GoldenCheckListAttack() }

    @Test
    fun checkListPartial() = shot("verdict_checks_partial") { GoldenCheckListPartial() }

    @Test
    fun checkListEmpty() = shot("verdict_checks_empty") { GoldenCheckListEmpty() }

    @Test
    fun simRows() = shot("verdict_sim_rows") { GoldenSimRows() }

    @Test
    fun monitoringStrips() = shot("verdict_monitoring_strips") { GoldenMonitoringStrips() }

    @Test
    fun monitoringPills() = shot("verdict_monitoring_pills") { GoldenMonitoringPills() }

    @Test
    fun strengthMeters() = shot("verdict_meters") { GoldenMeters() }

    @Test
    fun reasonRows() = shot("verdict_reasons") { GoldenReasons() }

    @Test
    fun caveatCards() = shot("verdict_caveat") { GoldenCaveat() }

    @Test
    fun metricTiles() = shot("verdict_metric_tiles") { GoldenMetricTiles() }

    private fun shot(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = null) {
            Box(Modifier.padding(NjMastTheme.spacing.screenSide)) { content() }
        }
}
