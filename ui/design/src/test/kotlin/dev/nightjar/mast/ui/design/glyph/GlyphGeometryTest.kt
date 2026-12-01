package dev.nightjar.mast.ui.design.glyph

import com.google.common.truth.Truth.assertThat
import kotlin.math.hypot
import org.junit.Test

/** The verdict glyph shape geometry follows the design build numbers. */
class GlyphGeometryTest {

    @Test
    fun glyphBurstHasTwelveTipsWithTheDesignRadii() {
        val points = GlyphGeometry.burst(12f, 12f, GlyphGeometry.GLYPH_BURST_OUTER, GlyphGeometry.GLYPH_BURST_INNER)
        assertThat(points.size / 2).isEqualTo(24)
        for (i in 0 until 24) {
            val r = hypot(points[i * 2] - 12f, points[i * 2 + 1] - 12f)
            val expected = if (i % 2 == 0) 11.4f else 8.8f
            assertThat(r).isWithin(TOLERANCE).of(expected)
        }
    }

    @Test
    fun glyphBurstStartsWithATipAtTheTop() {
        val points = GlyphGeometry.burst(12f, 12f, 11.4f, 8.8f)
        assertThat(points[0]).isWithin(TOLERANCE).of(12f)
        assertThat(points[1]).isWithin(TOLERANCE).of(12f - 11.4f)
    }

    @Test
    fun burstRejectsZeroSpikes() {
        assertThat(runCatching { GlyphGeometry.burst(0f, 0f, 2f, 1f, spikes = 0) }.isFailure).isTrue()
    }

    private companion object {
        const val TOLERANCE = 0.01f
    }
}
