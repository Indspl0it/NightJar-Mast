package dev.nightjar.mast.ui.design.glyph

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure geometry of the verdict glyph shapes, on the 24 unit viewBox.
 *
 * Points are stored as one [FloatArray] of x, y pairs. The code has no Android dependency, so unit tests
 * check it on the JVM.
 */
internal object GlyphGeometry {

    /** Glyph burst outer radius, on the 24 unit viewBox. */
    const val GLYPH_BURST_OUTER = 11.4f

    /** Glyph burst inner radius, on the 24 unit viewBox. */
    const val GLYPH_BURST_INNER = 8.8f

    /** Points of a star with [spikes] tips: the outer and inner radius alternate. The first point is the top tip. */
    fun burst(cx: Float, cy: Float, outer: Float, inner: Float, spikes: Int = 12): FloatArray {
        require(spikes > 0) { "A burst needs at least one spike" }
        val out = FloatArray(spikes * 2 * 2)
        for (i in 0 until spikes * 2) {
            val r = if (i % 2 == 0) outer else inner
            val a = PI * i / spikes - PI / 2
            out[i * 2] = cx + (r * cos(a)).toFloat()
            out[i * 2 + 1] = cy + (r * sin(a)).toFloat()
        }
        return out
    }
}
