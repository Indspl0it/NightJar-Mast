package dev.nightjar.mast.ui.onboarding.guide

import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of every Guide page in the shared matrix (dark and light): the list, the legend, the
 * limits, how it works, the LSPosed guide (not active, not known, active, no LSPosed manager), and
 * the page for an id that no page uses.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h1400dp-xxhdpi")
class GuideScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    private fun golden(name: String, height: Int = 1400, content: @androidx.compose.runtime.Composable () -> Unit) =
        screenshots.njScreenshot("guide_$name", height = height.dp) { content() }

    @Test
    fun home() = golden("home", 700) { GuideHomePage(onOpen = {}, onBack = {}) }

    @Test
    fun legend() = golden("legend", 2200) { LegendPage(onBack = {}) }

    @Test
    fun limits() = golden("limits", 1600) { LimitsGuidePage(onBack = {}) }

    @Test
    fun howItWorks() = golden("how_it_works", 900) { HowItWorksGuidePage(onReplay = {}, onBack = {}) }

    @Test
    fun lsposedNotActive() = golden("lsposed_not_active", 1500) {
        LsposedGuideContent(LsposedGuideState(root = true, bootModule = true, lsposed = false), {}, {})
    }

    @Test
    fun lsposedNoManager() = golden("lsposed_no_manager", 1500) {
        LsposedGuideContent(LsposedGuideState(root = true, bootModule = false, lsposed = false), onOpenLsposed = null, onBack = {})
    }

    @Test
    fun lsposedUnknown() = golden("lsposed_unknown", 1500) {
        LsposedGuideContent(LsposedGuideState(root = null, bootModule = null, lsposed = null), {}, {})
    }

    @Test
    fun lsposedActive() = golden("lsposed_active", 1500) {
        LsposedGuideContent(LsposedGuideState(root = true, bootModule = true, lsposed = true), {}, {})
    }

    @Test
    fun notFound() = golden("not_found", 500) { GuideNotFoundPage(onOpenList = {}, onBack = {}) }
}
