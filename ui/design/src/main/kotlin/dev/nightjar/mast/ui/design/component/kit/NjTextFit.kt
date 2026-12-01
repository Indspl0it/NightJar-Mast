package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer

/**
 * Measures text at the current density and font scale, so a layout can decide from real widths
 * (not from a fixed font-scale threshold) whether a label fits beside other content. A label that
 * does not fit moves below or onto its own line, and no word is ever broken in the middle.
 */
@Stable
class NjTextFit internal constructor(private val measurer: TextMeasurer) {

    /** The width in pixels of the longest word of [text] in [style]: the least width that avoids an in-word break. */
    fun longestWord(text: String, style: TextStyle): Int =
        text.split(WHITESPACE)
            .filter { it.isNotEmpty() }
            .maxOfOrNull { word -> measurer.measure(word, style, softWrap = false, maxLines = 1).size.width }
            ?: 0

    /** The width in pixels of [text] on one line in [style]. */
    fun line(text: String, style: TextStyle): Int =
        if (text.isEmpty()) 0 else measurer.measure(text, style, softWrap = false, maxLines = 1).size.width

    private companion object {
        val WHITESPACE = Regex("\\s+")
    }
}

/** A [NjTextFit] for the current density, font scale and font resolver. */
@Composable
fun rememberNjTextFit(): NjTextFit {
    val measurer = rememberTextMeasurer()
    return remember(measurer) { NjTextFit(measurer) }
}
