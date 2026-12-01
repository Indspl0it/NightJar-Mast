package dev.nightjar.mast.ui.design.theme

import androidx.compose.ui.text.style.TextDirection
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Text takes its direction from its own letters, so English text keeps its order in a right-to-left layout. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NjTypeDirectionTest {
    private val styles = with(njType) {
        mapOf(
            "headline" to headline, "topTitle" to topTitle, "brand" to brand, "cardTitle" to cardTitle,
            "rowTitle" to rowTitle, "button" to button, "body" to body, "sub" to sub, "section" to section,
            "rowSub" to rowSub, "chip" to chip, "chipSelected" to chipSelected, "eyebrow" to eyebrow,
            "tag" to tag, "navLabel" to navLabel, "navLabelActive" to navLabelActive, "netType" to netType,
            "chartAxis" to chartAxis, "mono" to mono, "bigNumber" to bigNumber, "heroTitle" to heroTitle,
            "sectionAside" to sectionAside, "simValue" to simValue,
        )
    }

    @Test
    fun `every type style takes the direction of its text`() {
        styles.forEach { (name, style) ->
            assertWithMessage(name).that(style.textDirection).isEqualTo(TextDirection.Content)
        }
    }

    @Test
    fun `the Material typography takes the direction of its text too`() {
        val typography = njType.toTypography()

        assertThat(typography.bodyLarge.textDirection).isEqualTo(TextDirection.Content)
        assertThat(typography.displayLarge.textDirection).isEqualTo(TextDirection.Content)
        assertThat(typography.headlineSmallEmphasized.textDirection).isEqualTo(TextDirection.Content)
    }
}
