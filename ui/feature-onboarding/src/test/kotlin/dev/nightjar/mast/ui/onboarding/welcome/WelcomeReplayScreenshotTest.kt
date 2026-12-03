package dev.nightjar.mast.ui.onboarding.welcome

import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The welcome screen opened again from the help: the button says "Next". Shared matrix. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class WelcomeReplayScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    @Test
    fun replay() = screenshots.njScreenshot("welcome_replay") {
        WelcomeScreen(replay = true, onGetStarted = {}, animate = false)
    }
}
