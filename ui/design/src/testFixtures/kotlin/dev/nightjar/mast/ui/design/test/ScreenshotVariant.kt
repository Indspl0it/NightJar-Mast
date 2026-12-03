package dev.nightjar.mast.ui.design.test

import kotlin.math.roundToInt

/**
 * One cell of the screenshot matrix: theme, font scale and layout direction.
 *
 * Every golden is recorded once per variant in [MATRIX] (dark and light). The file name carries [suffix], for
 * example `status_dark_font100_ltr.png`, so a reviewer sees the variant without opening the file.
 */
data class ScreenshotVariant(
    /** True for the dark theme, the design default. False for the light theme. */
    val dark: Boolean,
    /** Font scale: 1.0 for the default size, 2.0 for the largest system font. */
    val fontScale: Float,
    /** True for a right-to-left layout. */
    val rtl: Boolean,
) {
    init {
        require(fontScale.isFinite() && fontScale > 0f) { "Font scale must be a positive number" }
    }

    /** File name part of this variant: "dark_font100_ltr", "light_font200_rtl". */
    val suffix: String
        get() {
            val theme = if (dark) "dark" else "light"
            val direction = if (rtl) "rtl" else "ltr"
            return "${theme}_font${(fontScale * PERCENT).roundToInt()}_$direction"
        }

    companion object {
        private const val PERCENT = 100f

        /** The design reference variant: dark theme, font scale 1.0, left to right. */
        val DEFAULT: ScreenshotVariant = ScreenshotVariant(dark = true, fontScale = 1f, rtl = false)

        /** The matrix: the dark and the light theme at font scale 1.0, left to right. */
        val MATRIX: List<ScreenshotVariant> = listOf(
            ScreenshotVariant(dark = true, fontScale = 1f, rtl = false),
            ScreenshotVariant(dark = false, fontScale = 1f, rtl = false),
        )
    }
}
