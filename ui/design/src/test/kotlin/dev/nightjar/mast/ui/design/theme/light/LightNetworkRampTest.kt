package dev.nightjar.mast.ui.design.theme.light

import androidx.compose.ui.graphics.Color
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import kotlin.math.cbrt
import kotlin.math.pow
import kotlin.math.sqrt

/** The network ramp stays distinguishable in light mode, and stays away from the severity hues. */
class LightNetworkRampTest {

    private val c = njLightColors
    private val ramp = listOf("5G" to c.net5G, "4G" to c.net4G, "3G" to c.net3G, "2G" to c.net2G)
    private val severity = listOf("ok" to c.verdictOk, "warn" to c.verdictWarn, "bad" to c.verdictBad)

    @Test
    fun adjacentRampColoursDifferByAtLeastFifteen() {
        ramp.zipWithNext().forEach { (a, b) ->
            val delta = deltaE(a.second, b.second)
            assertWithMessage("${a.first} to ${b.first} is %.1f".format(delta)).that(delta).isAtLeast(MIN_ADJACENT)
        }
    }

    @Test
    fun noRampColourIsWithinTwentyOfASeverityColour() {
        ramp.forEach { (rampName, rampColor) ->
            severity.forEach { (severityName, severityColor) ->
                val delta = deltaE(rampColor, severityColor)
                assertWithMessage("$rampName to $severityName is %.1f".format(delta))
                    .that(delta).isGreaterThan(MIN_FROM_SEVERITY)
            }
        }
    }

    @Test
    fun twoGIsSlate() {
        val channels = listOf(c.net2G.red, c.net2G.green, c.net2G.blue)
        val saturation = (channels.max() - channels.min()) / channels.max()
        assertThat(saturation).isLessThan(SLATE_MAX_SATURATION)
        assertThat(c.net2G.blue).isGreaterThan(c.net2G.red)
    }

    @Test
    fun deltaEFormulaMatchesKnownValues() {
        assertThat(deltaE(Color.White, Color.White)).isWithin(TOLERANCE).of(0.0)
        // Black to white spans the full lightness axis.
        assertThat(deltaE(Color.Black, Color.White)).isWithin(0.01).of(100.0)
    }

    /** CIE76 colour difference in CIE L*a*b*, D65 white. */
    private fun deltaE(a: Color, b: Color): Double {
        val (l1, a1, b1) = lab(a)
        val (l2, a2, b2) = lab(b)
        return sqrt((l1 - l2).pow(2) + (a1 - a2).pow(2) + (b1 - b2).pow(2))
    }

    private fun lab(color: Color): Triple<Double, Double, Double> {
        val r = linear(color.red)
        val g = linear(color.green)
        val bl = linear(color.blue)
        val x = (0.4124 * r + 0.3576 * g + 0.1805 * bl) / WHITE_X
        val y = 0.2126 * r + 0.7152 * g + 0.0722 * bl
        val z = (0.0193 * r + 0.1192 * g + 0.9505 * bl) / WHITE_Z
        val fx = labF(x)
        val fy = labF(y)
        val fz = labF(z)
        return Triple(116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz))
    }

    private fun linear(channel: Float): Double {
        val v = channel.toDouble()
        return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    private fun labF(t: Double): Double = if (t > EPSILON) cbrt(t) else 7.787 * t + 16.0 / 116.0

    private companion object {
        const val MIN_ADJACENT = 15.0
        const val MIN_FROM_SEVERITY = 20.0
        const val SLATE_MAX_SATURATION = 0.3f
        const val TOLERANCE = 1e-6
        const val WHITE_X = 0.95047
        const val WHITE_Z = 1.08883
        const val EPSILON = 0.008856
    }
}
