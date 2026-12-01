package dev.nightjar.mast.app.wiring.downloader

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.ui.map.basemap.MapLabels
import java.io.File
import org.junit.Test

/** The label rule and the bundled glyph files must agree. */
class MapGlyphAssetsTest {

    private val dir = File("src/main/assets/map/glyphs/Noto Sans Regular")

    private fun file(block: Int) = File(dir, "$block-${block + 255}.pbf")

    @Test
    fun everyRangeThatLabelsLeaveOutHasNoGlyphFile() {
        for (range in MapLabels.NO_GLYPH_RANGES) {
            for (block in (range.first / 256 * 256)..(range.last / 256 * 256) step 256) {
                assertWithMessage("glyph file of block $block").that(file(block).exists()).isFalse()
            }
        }
    }

    @Test
    fun noLabelOfTheStyleTemplateHasLetterSpacing() {
        val template = File("src/main/assets/map/base_style.json").readText()
        val labels = Regex("\"text-field\"").findAll(template).count()
        // A label without the key draws with no letter spacing (the MapLibre default is 0).
        val values = Regex("\"text-letter-spacing\"\\s*:\\s*([^,}\\s]+)").findAll(template).map { it.groupValues[1] }.toList()

        assertThat(labels).isGreaterThan(0)
        assertThat(values.all { it.toDouble() == 0.0 }).isTrue()
    }

    @Test
    fun everyLabelLayerOfTheStyleTemplateUsesTheLabelTokens() {
        val template = File("src/main/assets/map/base_style.json").readText()
        val fonts = Regex("\"text-font\"\\s*:\\s*\"([^\"]+)\"").findAll(template).map { it.groupValues[1] }.toList()
        val fields = Regex("\"text-field\"\\s*:\\s*\"([^\"]+)\"").findAll(template).map { it.groupValues[1] }.toList()

        assertThat(fonts).isNotEmpty()
        assertThat(fonts.toSet()).containsExactly(MapLabels.FONT_TOKEN)
        assertThat(fields.toSet()).containsExactly(MapLabels.TOKEN)
    }

    @Test
    fun theRightToLeftScriptsThatStayOnTheGlyphFilesHaveThem() {
        // Hebrew and Arabic must not move to font faces, so their glyph files must stay.
        assertThat(file(1280).exists()).isTrue()
        assertThat(file(1536).exists()).isTrue()
    }
}
