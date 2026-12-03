package dev.nightjar.mast.ui.status.state.call

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the call banner on Status, open and folded, through the shared harness: dark, light, font scale
 * 2 and right to left.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.QUALIFIERS)
class CallBannerScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    @Test
    fun expanded() = screenshots.njScreenshot("call_banner_expanded", height = null) {
        Box(Modifier.padding(16.dp)) { CallBanner(expanded = true, onToggle = {}) }
    }

    @Test
    fun folded() = screenshots.njScreenshot("call_banner_folded", height = null) {
        Box(Modifier.padding(16.dp)) { CallBanner(expanded = false, onToggle = {}) }
    }
}
