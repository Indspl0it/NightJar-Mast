package dev.nightjar.mast.ui.onboarding.welcome

import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the welcome screen in the shared matrix: dark and light. The first run says "Continue", a replay from the help says "Next".
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class WelcomeScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    @Test
    fun firstRun() = screenshots.njScreenshot("welcome") {
        WelcomeScreen(replay = false, onGetStarted = {}, animate = false)
    }
}
