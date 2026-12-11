package dev.nightjar.mast.ui.design.glyph

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every glyph has a spoken description and the requested size. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h1600dp-xxhdpi")
class GlyphSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun everyGlyphKindHasItsSpokenName() {
        val expected = mapOf(
            VerdictKind.Ok to "Secure",
            VerdictKind.Warn to "Suspicious",
            VerdictKind.Bad to "Threat",
            VerdictKind.Info to "Info",
            VerdictKind.Fail to "Failed",
            VerdictKind.None to "None",
        )
        var kind by mutableStateOf(VerdictKind.Ok)
        composeRule.setContent { NjMastTheme { VerdictGlyph(kind) } }
        expected.forEach { (next, text) ->
            kind = next
            composeRule.waitForIdle()
            composeRule.onNodeWithContentDescription(text).assertExists()
        }
    }

    @Test
    fun glyphHasTheRequestedSize() {
        composeRule.setContent { NjMastTheme { VerdictGlyph(VerdictKind.Warn, size = 40.dp) } }
        composeRule.onNodeWithContentDescription("Suspicious")
            .assertWidthIsEqualTo(40.dp)
            .assertHeightIsEqualTo(40.dp)
    }
}
