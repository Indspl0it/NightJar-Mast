package dev.nightjar.mast.store.export.pdf

/**
 * One laid-out page of the PDF summary: drawing steps in page points (1/72 inch), origin at the
 * top left. The layout makes these steps without Android graphics, so tests can read every page,
 * and [SummaryPdfRenderer] paints them on a `PdfDocument` page.
 */
data class PdfPage(val ops: List<PdfOp>)

/** A point on the page. */
data class PdfPoint(val x: Float, val y: Float)

/** One drawing step of a page. */
sealed interface PdfOp {
    /** A line of text. [x] is the left end of the text, [baseline] its base line. */
    data class Text(val x: Float, val baseline: Float, val text: String, val style: PdfStyle, val ink: PdfInk) : PdfOp

    /** A filled rectangle. */
    data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float, val ink: PdfInk) : PdfOp

    /** A straight line. */
    data class Rule(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val ink: PdfInk) : PdfOp

    /** A filled polygon. */
    data class Polygon(val points: List<PdfPoint>, val ink: PdfInk) : PdfOp

    /** A filled circle. */
    data class Dot(val cx: Float, val cy: Float, val radius: Float, val ink: PdfInk) : PdfOp
}

/**
 * The text styles of the summary.
 *
 * @property size the font size in points.
 * @property bold true for the bold face.
 * @property mono true for the fixed-width face (hashes).
 */
enum class PdfStyle(val size: Float, val bold: Boolean, val mono: Boolean = false) {
    TITLE(20f, true),
    HEADING(15f, true),
    SUBHEADING(12f, true),
    VERDICT(12f, true),
    BODY(10.5f, false),
    META(9f, false),
    NOTE(9.5f, false),
    CHART(8f, false),
    HASH(8f, false, mono = true),
    ;

    /** The distance from one base line to the next. */
    val lineHeight: Float get() = size * LINE_SPACING

    private companion object {
        const val LINE_SPACING = 1.4f
    }
}

/**
 * The colour roles of the summary. [PdfPalette] gives each role its colour from the summary style
 * sheet, which the build generates from the NjMastTheme tokens, so this code names no colour value.
 * The warn and bad roles take neutral text tokens: the shape carries the verdict, and no red or
 * amber colour reaches the export.
 *
 * Colour budget: the verdict roles colour only the verdict shape (one severity mark per incident),
 * and the network roles colour only the incident chart. Text never uses them.
 *
 * @property token the custom property name in the `:root` block of the style sheet.
 */
enum class PdfInk(val token: String) {
    TEXT1("text1"),
    TEXT2("text2"),
    TEXT3("text3"),
    LINE("line"),
    NET_5G("net5g"),
    NET_4G("net4g"),
    NET_3G("net3g"),
    NET_2G("net2g"),
    NEUTRAL("chart-neutral"),
    VERDICT_OK("verdict-ok"),
    VERDICT_WARN("verdict-warn"),
    VERDICT_BAD("verdict-bad"),
    ;

    /** True for the severity roles of the verdict shape. */
    val severity: Boolean get() = this == VERDICT_OK || this == VERDICT_WARN || this == VERDICT_BAD
}

/** Gives the width of a text in points, in a style. The renderer measures with the real font. */
fun interface TextMeasurer {
    fun width(text: String, style: PdfStyle): Float
}
