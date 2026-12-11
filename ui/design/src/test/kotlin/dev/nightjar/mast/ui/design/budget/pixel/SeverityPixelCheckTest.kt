package dev.nightjar.mast.ui.design.budget.pixel

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.glyph.VerdictGlyph
import dev.nightjar.mast.ui.design.glyph.VerdictKind
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.design.theme.light.njLightColors
import dev.nightjar.mast.ui.design.theme.njDarkColors
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The pixel check on composed content: it reads the regions from the semantics tree, captures the
 * frame, and fails for severity colour in text or in a button. These are deliberate violations.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h200dp-xxhdpi")
class SeverityPixelCheckTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `red text fails the pixel check`() {
        show { Text("Threat", color = njDarkColors.verdictBad, fontSize = 32.sp, fontWeight = FontWeight.Bold) }
        val error = assertThrows(AssertionError::class.java) {
            composeRule.assertSeverityPixels(dark = true, maxMarks = 10, tag = FRAME)
        }
        assertThat(error.message).contains("text \"Threat\"")
    }

    @Test
    fun `amber text in the light theme fails the light check`() {
        show(dark = false) {
            Text("Suspicious", color = njLightColors.verdictWarn, fontSize = 32.sp, fontWeight = FontWeight.Bold)
        }
        val error = assertThrows(AssertionError::class.java) {
            composeRule.assertSeverityPixels(dark = false, maxMarks = 10, tag = FRAME)
        }
        assertThat(error.message).contains("text \"Suspicious\"")
    }

    @Test
    fun `a button with a severity fill fails the pixel check`() {
        show {
            Box(
                Modifier
                    .size(120.dp, 48.dp)
                    .background(njDarkColors.verdictBad)
                    .clickable(role = Role.Button, onClickLabel = "Block 2G") {},
            )
        }
        val error = assertThrows(AssertionError::class.java) {
            composeRule.assertSeverityPixels(dark = true, maxMarks = 10, tag = FRAME)
        }
        assertThat(error.message).contains("a button")
    }

    @Test
    fun `neutral text and one glyph keep the budget`() {
        show {
            Row {
                VerdictGlyph(VerdictKind.Bad, size = 32.dp)
                Text("Threat", color = NjMastTheme.colors.text1, fontSize = 24.sp)
            }
        }
        composeRule.assertSeverityPixels(dark = true, maxMarks = 1, tag = FRAME)
    }

    @Test
    fun `a leading glyph inside a clickable row is exempt`() {
        show {
            Row(Modifier.clickable(role = Role.Button) {}.padding(8.dp)) {
                VerdictGlyph(VerdictKind.Warn, size = 32.dp)
                Text("Paging on SIM 2", color = NjMastTheme.colors.text1, fontSize = 20.sp)
            }
        }
        composeRule.assertSeverityPixels(dark = true, maxMarks = 1, tag = FRAME)
    }

    @Test
    fun `two glyphs far apart are two marks, more than one recorded mark`() {
        show {
            Row {
                VerdictGlyph(VerdictKind.Bad, size = 32.dp)
                Box(Modifier.size(120.dp, 32.dp))
                VerdictGlyph(VerdictKind.Bad, size = 32.dp)
            }
        }
        val error = assertThrows(AssertionError::class.java) {
            composeRule.assertSeverityPixels(dark = true, maxMarks = 1, tag = FRAME)
        }
        assertThat(error.message).contains("2 marks")
    }

    @Test
    fun `a missing frame tag fails with a clear message`() {
        show { Text("Plain", color = NjMastTheme.colors.text1) }
        assertThrows(AssertionError::class.java) {
            composeRule.assertSeverityPixels(dark = true, maxMarks = 1, tag = "no-such-tag")
        }
    }

    @Test
    fun `the regions name text as guarded and the glyph as exempt`() {
        show {
            Row {
                VerdictGlyph(VerdictKind.Bad, size = 32.dp)
                Text("Threat", color = NjMastTheme.colors.text1)
            }
        }
        composeRule.waitForIdle()
        val node = composeRule.onNodeWithTag(FRAME, useUnmergedTree = true).fetchSemanticsNode()
        val regions = severityRegions(node)
        assertThat(regions.guarded.map { it.kind to it.label })
            .containsExactly(GuardedRegion.Kind.TEXT to "Threat")
        assertThat(regions.exempt).hasSize(1)
        assertThat(regions.exempt.single().left).isAtLeast(0)
    }

    private fun show(dark: Boolean = true, content: @Composable () -> Unit) {
        composeRule.setContent {
            NjMastTheme(dark = dark) {
                Box(Modifier.testTag(FRAME).background(NjMastTheme.colors.bg).padding(16.dp)) { content() }
            }
        }
    }

    private companion object {
        const val FRAME = "pixel-check-frame"
    }
}
