package dev.nightjar.mast.ui.design.theme

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.glyph.VerdictKind
import dev.nightjar.mast.ui.design.theme.light.njLightColors
import org.junit.Test

class NjPalettesTest {

    @Test
    fun thePalettesAreTheThemePalettes() {
        assertThat(njColors(dark = true)).isSameInstanceAs(njColorsFor(true))
        assertThat(njColors(dark = false)).isSameInstanceAs(njColorsFor(false))
        assertThat(njColors(dark = true)).isSameInstanceAs(njDarkColors)
        assertThat(njColors(dark = false)).isSameInstanceAs(njLightColors)
    }

    @Test
    fun verdictShapeColoursAreTheGlyphColours() {
        listOf(true, false).forEach { dark ->
            val c = njColors(dark)
            assertThat(c.verdictShapeColor(VerdictKind.Ok)).isEqualTo(c.verdictOk)
            assertThat(c.verdictShapeColor(VerdictKind.Warn)).isEqualTo(c.verdictWarn)
            assertThat(c.verdictShapeColor(VerdictKind.Bad)).isEqualTo(c.verdictBad)
            assertThat(c.verdictShapeColor(VerdictKind.Info)).isEqualTo(c.text2)
            assertThat(c.verdictShapeColor(VerdictKind.Fail)).isEqualTo(c.text3)
            assertThat(c.verdictShapeColor(VerdictKind.None)).isEqualTo(c.controlOff)
        }
    }
}
