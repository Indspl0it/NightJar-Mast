package dev.nightjar.mast.ui.design.component.protect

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
 * Goldens of the protect components at the 390 dp design width in the shared matrix (dark and light). Reviewers
 * compare the dark goldens with the matching crops of the design Protect and Map reference renders.
 *
 * Recorded differences from the mockups: the inactive shield row (the mockups have none) is not on a mockup screen. The NEW pin
 * badge uses the `net2G` fill (the Map mockup draws a neutral tag).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1600dp-xxhdpi")
class ProtectScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    @Test
    fun levelGuard() = shot("protect_level_guard") { GoldenLevels() }

    @Test
    fun levelUnknown() = shot("protect_level_unknown") { GoldenLevels(level = null) }

    @Test
    fun towerPins() = shot("protect_tower_pins") { GoldenTowerPins() }

    private fun shot(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = null) {
            Box(Modifier.padding(NjMastTheme.spacing.screenSide)) { content() }
        }
}
