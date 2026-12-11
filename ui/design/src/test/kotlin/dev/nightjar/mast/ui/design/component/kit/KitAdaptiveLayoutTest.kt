package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The adaptive kit layouts at 100% and 200% font: button rows, the segmented control and the row
 * end text. A word is never broken in the middle, so a label that does not fit beside the others
 * moves under them.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class KitAdaptiveLayoutTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun show(fontScale: Float, content: @Composable () -> Unit) {
        composeRule.setContent {
            NjMastTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) { content() }
            }
        }
    }

    private fun bounds(text: String): Rect =
        composeRule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun lines(text: String): Int {
        val results = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText(text, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(results)
        return results.first().lineCount
    }

    @Test
    fun buttonsShareOneRowWhenTheirLabelsFit() {
        show(fontScale = 1f) {
            NjButtonRow {
                NjButton("Close", onClick = {}, style = NjButtonStyle.Outlined)
                NjButton("Restore", onClick = {})
            }
        }
        composeRule.waitForIdle()
        assertThat(bounds("Close").top).isEqualTo(bounds("Restore").top)
    }

    @Test
    fun buttonsStackAtFullWidthWhenTheirLabelsDoNotFitInOneRow() {
        show(fontScale = 2f) {
            NjButtonRow {
                NjButton("Close", onClick = {}, style = NjButtonStyle.Outlined)
                NjButton("Restore everything", onClick = {})
            }
        }
        composeRule.waitForIdle()
        assertThat(bounds("Restore everything").top).isGreaterThan(bounds("Close").bottom)
        assertThat(lines("Close")).isEqualTo(1)
    }

    @Test
    fun segmentsShareOneRowWhenTheirWordsFit() {
        show(fontScale = 1f) {
            NjSegmented(
                segments = listOf(NjSegment("Relaxed"), NjSegment("Balanced"), NjSegment("Strict")),
                selectedIndex = 1,
                onSelect = {},
            )
        }
        composeRule.waitForIdle()
        assertThat(bounds("Relaxed").top).isEqualTo(bounds("Balanced").top)
    }

    @Test
    fun segmentsStackWhenAWordDoesNotFitItsShare() {
        show(fontScale = 2f) {
            NjSegmented(
                segments = listOf(NjSegment("Relaxed"), NjSegment("Balanced"), NjSegment("Strict")),
                selectedIndex = 1,
                onSelect = {},
            )
        }
        composeRule.waitForIdle()
        assertThat(bounds("Balanced").top).isGreaterThan(bounds("Relaxed").bottom)
        assertThat(lines("Balanced")).isEqualTo(1)
    }

    @Test
    fun rowEndTextSitsBesideTheTitleWhenItFits() {
        show(fontScale = 1f) { NjRow(title = "LSPosed plug-in", end = "Not active") }
        composeRule.waitForIdle()
        assertThat(bounds("Not active").top).isLessThan(bounds("LSPosed plug-in").bottom)
    }

    @Test
    fun rowEndTextMovesBelowWhenItWouldLeaveLessThanSixtyPercentForTheText() {
        show(fontScale = 1f) {
            NjRow(
                title = "Modem data",
                sub = "Message contents are encrypted in the modem's logs on this phone.",
                end = "Not known on this phone",
            )
        }
        composeRule.waitForIdle()
        assertThat(bounds("Not known on this phone").top).isAtLeast(bounds("Modem data").bottom)
    }

    @Test
    fun rowEndTextMovesBelowTheTitleAtLargeFontWithoutBreakingAWord() {
        show(fontScale = 2f) { NjRow(title = "LSPosed plug-in", end = "Not installed yet") }
        composeRule.waitForIdle()
        assertThat(bounds("Not installed yet").top).isAtLeast(bounds("LSPosed plug-in").bottom)
        assertThat(lines("LSPosed plug-in")).isAtMost(2)
    }
}
