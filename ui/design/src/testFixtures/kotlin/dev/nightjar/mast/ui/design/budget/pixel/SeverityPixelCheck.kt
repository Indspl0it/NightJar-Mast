package dev.nightjar.mast.ui.design.budget.pixel

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import dev.nightjar.mast.ui.design.budget.recorder.ColourBudgetCounts
import dev.nightjar.mast.ui.design.test.NJ_SCREENSHOT_FRAME_TAG
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** The most guarded regions that a report names. More are counted in one line. */
private const val REPORT_LIMIT = 10

/** The most semantics nodes that a walk visits, so that a broken tree cannot loop for ever. */
private const val NODE_LIMIT = 100_000

/** The default merge distance between the parts of one mark, in dp. */
const val DEFAULT_MARK_MERGE_DP: Float = 6f

/**
 * The places where severity pixels must not be, and the places that are exempt, of one screen.
 *
 * @property guarded Text nodes and buttons.
 * @property exempt Images (glyphs and icons) and described graphics with no role and no text
 *   (charts, hero rings). A glyph inside a button, for example the leading glyph of a clickable
 *   row, is allowed.
 */
data class SeverityRegions(val guarded: List<GuardedRegion>, val exempt: List<PixelRect>)

/**
 * The colour budget rules that the pixels of this scan break, in words. Empty when the pixels keep
 * the budget.
 *
 * A rule is broken when a severity pixel is inside a guarded region and outside every exempt
 * region, or when the pixels form more than [maxMarks] marks.
 */
fun SeverityScan.violations(regions: SeverityRegions, maxMarks: Int): List<String> = buildList {
    val hits = regions.guarded.mapNotNull { region ->
        val count = pixelsInside(region.bounds, regions.exempt)
        if (count > 0) region to count else null
    }
    hits.take(REPORT_LIMIT).forEach { (region, count) ->
        val where = if (region.kind == GuardedRegion.Kind.TEXT) "text" else "a button"
        add("$count severity pixels in $where \"${region.label}\" at ${region.bounds}")
    }
    if (hits.size > REPORT_LIMIT) add("and ${hits.size - REPORT_LIMIT} more regions with severity pixels")
    if (markCount > maxMarks.coerceAtLeast(0)) {
        add("severity pixels form $markCount marks, but the screen recorded at most ${maxMarks.coerceAtLeast(0)}")
    }
}

/**
 * The most severity marks the screen may draw: every recorded severity use (top marks, chart marks,
 * row leads and the uses in no known place). Each use draws at most one mark.
 */
fun ColourBudgetCounts.severityMarkLimit(): Int = topMarks + chartMarksPerChart.sum() + rowLeads + other

/** [bitmap] as a [PixelImage]. */
fun PixelImage.Companion.of(bitmap: Bitmap): PixelImage {
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    return PixelImage(bitmap.width, bitmap.height, pixels)
}

/**
 * The guarded and exempt regions under [frame], in pixels relative to the frame. It reads the
 * unmerged semantics tree: a node with text is guarded as text, a node with role Button is guarded
 * as a button, and a node with role Image is exempt.
 */
fun severityRegions(frame: SemanticsNode): SeverityRegions {
    val origin = frame.boundsInRoot
    val guarded = ArrayList<GuardedRegion>()
    val exempt = ArrayList<PixelRect>()
    val stack = ArrayDeque<SemanticsNode>()
    stack.addLast(frame)
    var visited = 0
    while (stack.isNotEmpty() && visited < NODE_LIMIT) {
        val node = stack.removeLast()
        visited++
        val bounds = node.boundsInRoot.relativeTo(origin)
        val config = node.config
        val text = config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }
            ?: config.getOrNull(SemanticsProperties.EditableText)?.text
        if (text != null) guarded += GuardedRegion(bounds, GuardedRegion.Kind.TEXT, text)
        val role = config.getOrNull(SemanticsProperties.Role)
        when {
            role == Role.Button -> guarded += GuardedRegion(bounds, GuardedRegion.Kind.BUTTON, label(node))
            role == Role.Image -> exempt += bounds
            // A described graphic with no role and no text: a chart, a hero ring or a glyph.
            role == null && text == null && config.getOrNull(SemanticsProperties.ContentDescription) != null ->
                exempt += bounds
        }
        node.children.forEach { stack.addLast(it) }
    }
    check(stack.isEmpty()) { "The semantics tree has more than $NODE_LIMIT nodes" }
    return SeverityRegions(guarded, exempt)
}

/**
 * Captures the node with [tag] (the screenshot frame by default), scans it for the severity hues of
 * the dark or light theme, and fails when severity pixels are in text or a button, or form more
 * than [maxMarks] marks. Call it after the content settles, next to the golden.
 *
 * @param maxMarks The recorded number of marks, for example [severityMarkLimit] of the recording.
 * @param mergeDistanceDp Parts of one mark closer than this distance join into one mark.
 */
fun ComposeContentTestRule.assertSeverityPixels(
    dark: Boolean,
    maxMarks: Int,
    tag: String = NJ_SCREENSHOT_FRAME_TAG,
    mergeDistanceDp: Float = DEFAULT_MARK_MERGE_DP,
) {
    waitForIdle()
    val frame = onNodeWithTag(tag, useUnmergedTree = true)
    val node = frame.fetchSemanticsNode("No node with the tag \"$tag\"")
    val image = PixelImage.of(frame.captureToImage().asAndroidBitmap())
    val mergePx = (mergeDistanceDp.coerceAtLeast(0f) * density.density).roundToInt()
    val scan = SeverityPixelScanner.scan(image, SeverityPalette.forTheme(dark), mergePx)
    val problems = scan.violations(severityRegions(node), maxMarks)
    if (problems.isNotEmpty()) {
        throw AssertionError("Colour budget broken in pixels:\n" + problems.joinToString("\n") { "- $it" })
    }
}

private fun Rect.relativeTo(origin: Rect): PixelRect = PixelRect(
    left = floor(left - origin.left).toInt(),
    top = floor(top - origin.top).toInt(),
    right = ceil(right - origin.left).toInt(),
    bottom = ceil(bottom - origin.top).toInt(),
)

private fun label(node: SemanticsNode): String =
    node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")
        ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }
        ?: "button ${node.id}"
