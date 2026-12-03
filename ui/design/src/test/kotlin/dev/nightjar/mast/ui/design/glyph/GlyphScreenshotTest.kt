package dev.nightjar.mast.ui.design.glyph

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the verdict glyphs in the shared matrix (dark and light). The glyph sheet matches
 * the design glyph crops. Every glyph has its text beside it, as the screens do.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h900dp-xxhdpi")
class GlyphScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    @Test
    fun glyphSheet() = screenshots.njScreenshot("glyph_sheet", height = null) { GlyphSheet() }
}

@Composable
private fun GlyphSheet() {
    val c = NjMastTheme.colors
    val t = NjMastTheme.type
    Column(
        modifier = Modifier.background(c.bg).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        VerdictKind.values().forEach { kind ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf(24.dp, 40.dp, 64.dp).forEach { size -> VerdictGlyph(kind, size) }
                Text(kind.name, style = t.body, color = c.text1)
            }
        }
    }
}
