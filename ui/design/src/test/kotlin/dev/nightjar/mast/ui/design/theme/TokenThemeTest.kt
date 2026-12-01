package dev.nightjar.mast.ui.design.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.test.NjComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The theme entry provides every token set and fills the M3 theme. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1600dp-xxhdpi")
class TokenThemeTest {

    @get:Rule
    val rule = NjComposeRule()

    private val composeRule get() = rule.compose

    @Test
    fun themeProvidesTokensThroughCompositionLocals() {
        var colors: NjColors? = null
        var type: NjType? = null
        var shapes: NjShapes? = null
        var spacing: NjSpacing? = null
        var sizes: NjSizes? = null
        composeRule.setContent {
            NjMastTheme {
                colors = NjMastTheme.colors
                type = NjMastTheme.type
                shapes = NjMastTheme.shapes
                spacing = NjMastTheme.spacing
                sizes = NjMastTheme.sizes
            }
        }
        composeRule.waitForIdle()
        assertThat(colors).isSameInstanceAs(njDarkColors)
        assertThat(type).isSameInstanceAs(njType)
        assertThat(shapes).isSameInstanceAs(njShapes)
        assertThat(spacing).isSameInstanceAs(njSpacing)
        assertThat(sizes).isSameInstanceAs(njSizes)
    }

    @Test
    fun themeFillsTheM3ColourSchemeTypographyAndShapes() {
        var scheme: ColorScheme? = null
        var typography: Typography? = null
        var m3Shapes: Shapes? = null
        composeRule.setContent {
            NjMastTheme {
                scheme = MaterialTheme.colorScheme
                typography = MaterialTheme.typography
                m3Shapes = MaterialTheme.shapes
            }
        }
        composeRule.waitForIdle()
        assertThat(scheme?.background).isEqualTo(njDarkColors.bg)
        assertThat(scheme?.surfaceContainerLow).isEqualTo(njDarkColors.surface1)
        assertThat(scheme?.primary).isEqualTo(njDarkColors.primary)
        assertThat(scheme?.onSurface).isEqualTo(njDarkColors.text1)
        assertThat(typography?.bodyLarge).isEqualTo(njType.body)
        assertThat(typography?.headlineMedium).isEqualTo(njType.headline)
        assertThat(m3Shapes?.small).isEqualTo(njShapes.listTile)
        assertThat(m3Shapes?.extraLarge).isEqualTo(njShapes.largeContainer)
    }

    @Test
    fun darkIsTheDefaultTheme() {
        var isDark: Boolean? = null
        composeRule.setContent {
            NjMastTheme { isDark = NjMastTheme.colors.isDark }
        }
        composeRule.waitForIdle()
        assertThat(isDark).isTrue()
    }
}
