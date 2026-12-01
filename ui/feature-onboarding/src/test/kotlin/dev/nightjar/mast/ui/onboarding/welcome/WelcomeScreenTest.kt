package dev.nightjar.mast.ui.onboarding.welcome

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlin.test.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class WelcomeScreenTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun getStartedOpensTheDeviceCheck() {
        var opened = 0
        compose.setContent {
            NjMastTheme(dark = true) { WelcomeScreen(replay = false, onGetStarted = { opened++ }, animate = false) }
        }
        compose.onNodeWithText("Cellular security\nfor rooted Android").assertIsDisplayed()
        compose.onNodeWithText("Detection").assertIsDisplayed()
        compose.onNodeWithText("Hardening").assertIsDisplayed()
        compose.onNodeWithText("Research mode").assertIsDisplayed()
        compose.onNodeWithText("Requirements").assertIsDisplayed()
        compose.onNodeWithText("Optional, applies at boot").assertIsDisplayed()
        compose.onNodeWithText("Continue").performClick()
        assertEquals(1, opened)
    }

    @Test
    fun replayModeSaysNext() {
        var opened = 0
        compose.setContent {
            NjMastTheme(dark = true) { WelcomeScreen(replay = true, onGetStarted = { opened++ }, animate = false) }
        }
        compose.onNodeWithText("Next").performClick()
        assertEquals(1, opened)
    }
}
