package dev.nightjar.mast.ui.design.budget.pixel

import kotlin.math.cbrt
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The two severity hues of one theme as ARGB values. They are the theme tokens `verdictBad` and
 * `verdictWarn`. A test in this module checks that they match the theme.
 */
data class SeverityPalette(val bad: Int, val warn: Int) {
    companion object {
        /** The dark theme: `verdictBad` #FF8A72 (also the chart mark) and `verdictWarn` #F2C46B. */
        val Dark: SeverityPalette = SeverityPalette(bad = 0xFFFF8A72.toInt(), warn = 0xFFF2C46B.toInt())

        /** The light theme: `verdictBad` #B53A22 (also the chart mark) and `verdictWarn` #7C5400. */
        val Light: SeverityPalette = SeverityPalette(bad = 0xFFB53A22.toInt(), warn = 0xFF7C5400.toInt())

        /** The palette of the dark or the light theme. */
        fun forTheme(dark: Boolean): SeverityPalette = if (dark) Dark else Light
    }
}

/** Which severity hue a pixel is near. */
enum class SeverityHue { BAD, WARN }

/** A rectangle of pixels. [right] and [bottom] are not inside it. An empty rectangle holds no pixel. */
data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    /** True when the rectangle holds no pixel. */
    val isEmpty: Boolean get() = right <= left || bottom <= top

    /** True when the pixel at [x], [y] is inside. */
    fun contains(x: Int, y: Int): Boolean = x in left until right && y in top until bottom

    /** This rectangle cut to the image of [width] by [height] pixels. */
    fun clip(width: Int, height: Int): PixelRect =
        PixelRect(left.coerceIn(0, width), top.coerceIn(0, height), right.coerceIn(0, width), bottom.coerceIn(0, height))
}

/**
 * An opaque image as ARGB pixels, row by row.
 *
 * @throws IllegalArgumentException when a size is negative or [argb] does not hold exactly
 *   [width] × [height] pixels.
 */
class PixelImage(val width: Int, val height: Int, val argb: IntArray) {
    init {
        require(width >= 0 && height >= 0) { "An image size cannot be negative: $width × $height" }
        require(width.toLong() * height == argb.size.toLong()) {
            "The image has ${argb.size} pixels, but $width × $height needs ${width.toLong() * height}"
        }
    }

    /** The ARGB value at [x], [y]. */
    operator fun get(x: Int, y: Int): Int = argb[y * width + x]

    /** Factories in other files, for example from an Android bitmap. */
    companion object
}

/**
 * One severity mark: severity pixels that touch, or that lie closer together than the merge
 * distance (for example the ring and the bar of one glyph).
 *
 * @property bounds The smallest rectangle that holds all its pixels.
 * @property pixels How many severity pixels it has.
 * @property hue The hue of most of its pixels.
 */
data class SeverityMark(val bounds: PixelRect, val pixels: Int, val hue: SeverityHue)

/**
 * The result of a scan: where the severity pixels are and which marks they form.
 *
 * @property severityPixels The number of pixels near a severity hue.
 * @property marks The marks, from top to bottom, then from left to right. At most
 *   [SeverityPixelScanner.MAX_MARKS].
 * @property droppedMarks The marks found after [SeverityPixelScanner.MAX_MARKS], which are not in
 *   [marks]. They still count in [markCount].
 */
class SeverityScan internal constructor(
    val width: Int,
    val height: Int,
    private val mask: ByteArray,
    val severityPixels: Int,
    val marks: List<SeverityMark>,
    val droppedMarks: Int,
) {
    /** The number of marks, with the dropped marks. */
    val markCount: Int get() = marks.size + droppedMarks

    /** The hue of the pixel at [x], [y], or null when it is not near a severity hue. */
    fun hueAt(x: Int, y: Int): SeverityHue? {
        if (x !in 0 until width || y !in 0 until height) return null
        return when (mask[y * width + x]) {
            MASK_BAD -> SeverityHue.BAD
            MASK_WARN -> SeverityHue.WARN
            else -> null
        }
    }

    /** The severity pixels inside [rect] and outside every rectangle in [exempt]. */
    fun pixelsInside(rect: PixelRect, exempt: List<PixelRect> = emptyList()): Int {
        val area = rect.clip(width, height)
        if (area.isEmpty) return 0
        var count = 0
        for (y in area.top until area.bottom) {
            val row = y * width
            for (x in area.left until area.right) {
                if (mask[row + x] != MASK_NONE && exempt.none { it.contains(x, y) }) count++
            }
        }
        return count
    }

    internal companion object {
        const val MASK_NONE: Byte = 0
        const val MASK_BAD: Byte = 1
        const val MASK_WARN: Byte = 2
    }
}

/** A place where severity pixels must not be: a text node or a button. */
data class GuardedRegion(val bounds: PixelRect, val kind: Kind, val label: String) {
    /** What the region is. */
    enum class Kind { TEXT, BUTTON }
}

/**
 * Finds the pixels of an image that are within ΔE [SeverityPixelScanner.DEFAULT_MAX_DELTA_E] of a
 * severity hue, and groups them into marks.
 *
 * The colour difference is CIE76: the distance in CIELAB (D65), from sRGB. A pixel that is not
 * fully opaque is blended over black first, the same as the golden file shows it on a dark frame.
 */
object SeverityPixelScanner {
    /** The colour difference within which a pixel counts as a severity hue. */
    const val DEFAULT_MAX_DELTA_E: Double = 6.0

    /** The most marks that a scan lists. More marks are counted but not listed. */
    const val MAX_MARKS: Int = 1_000

    /** The most distinct colours that the colour cache holds. */
    private const val CACHE_LIMIT: Int = 1 shl 16

    /**
     * Scans [image] for the hues of [palette].
     *
     * @param mergeDistancePx Severity pixels closer than this distance (in pixels, on each axis)
     *   belong to one mark. Use about 6 dp, so that the parts of one glyph form one mark, and two
     *   glyphs on rows 48 dp apart stay two marks. A negative value counts as 0.
     * @throws IllegalArgumentException when [maxDeltaE] is not a number of 0 or more.
     */
    fun scan(
        image: PixelImage,
        palette: SeverityPalette,
        mergeDistancePx: Int,
        maxDeltaE: Double = DEFAULT_MAX_DELTA_E,
    ): SeverityScan {
        require(!maxDeltaE.isNaN() && maxDeltaE >= 0.0) { "The colour difference must be 0 or more: $maxDeltaE" }
        val bad = Lab.of(palette.bad)
        val warn = Lab.of(palette.warn)
        val cache = HashMap<Int, Byte>()
        val mask = ByteArray(image.argb.size)
        var severityPixels = 0
        for (i in image.argb.indices) {
            val rgb = opaque(image.argb[i])
            val kind = cache[rgb] ?: classify(Lab.of(rgb), bad, warn, maxDeltaE).also {
                if (cache.size < CACHE_LIMIT) cache[rgb] = it
            }
            mask[i] = kind
            if (kind != SeverityScan.MASK_NONE) severityPixels++
        }
        val (marks, dropped) = groupMarks(image.width, image.height, mask, max(0, mergeDistancePx))
        return SeverityScan(image.width, image.height, mask, severityPixels, marks, dropped)
    }

    private fun classify(colour: Lab, bad: Lab, warn: Lab, maxDeltaE: Double): Byte {
        val toBad = colour.deltaE(bad)
        val toWarn = colour.deltaE(warn)
        return when {
            toBad <= maxDeltaE && toBad <= toWarn -> SeverityScan.MASK_BAD
            toWarn <= maxDeltaE -> SeverityScan.MASK_WARN
            else -> SeverityScan.MASK_NONE
        }
    }

    /** [argb] blended over black and made opaque. */
    private fun opaque(argb: Int): Int {
        val alpha = (argb ushr 24) and 0xFF
        if (alpha == 0xFF) return argb
        fun channel(shift: Int) = (((argb ushr shift) and 0xFF) * alpha + 127) / 255
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    /**
     * Groups the severity pixels into connected parts (8 neighbours), then joins parts whose
     * bounds lie within [merge] pixels of each other. The work is linear in the pixel count for
     * the parts and quadratic in the number of parts for the join, so the parts are capped.
     */
    private fun groupMarks(width: Int, height: Int, mask: ByteArray, merge: Int): Pair<List<SeverityMark>, Int> {
        val parts = ArrayList<Part>()
        var droppedParts = 0
        val seen = BooleanArray(mask.size)
        val queue = IntArray(mask.size)
        for (start in mask.indices) {
            if (mask[start] == SeverityScan.MASK_NONE || seen[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            seen[start] = true
            var left = width
            var top = height
            var right = -1
            var bottom = -1
            var badCount = 0
            var total = 0
            while (head < tail) {
                val index = queue[head++]
                val x = index % width
                val y = index / width
                left = min(left, x)
                top = min(top, y)
                right = max(right, x)
                bottom = max(bottom, y)
                total++
                if (mask[index] == SeverityScan.MASK_BAD) badCount++
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny !in 0 until height) continue
                    for (dx in -1..1) {
                        val nx = x + dx
                        if ((dx == 0 && dy == 0) || nx !in 0 until width) continue
                        val next = ny * width + nx
                        if (!seen[next] && mask[next] != SeverityScan.MASK_NONE) {
                            seen[next] = true
                            queue[tail++] = next
                        }
                    }
                }
            }
            if (parts.size < MAX_PARTS) {
                parts += Part(PixelRect(left, top, right + 1, bottom + 1), total, badCount)
            } else {
                droppedParts++
            }
        }
        val joined = joinParts(parts, merge)
        val sorted = joined.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
        val marks = sorted.take(MAX_MARKS).map { part ->
            val hue = if (part.bad * 2 >= part.total) SeverityHue.BAD else SeverityHue.WARN
            SeverityMark(part.bounds, part.total, hue)
        }
        // A dropped part may belong to a listed mark. Counting it as its own mark can only make
        // the check stricter, never let a broken screen pass.
        return marks to (sorted.size - marks.size + droppedParts)
    }

    private fun joinParts(parts: List<Part>, merge: Int): List<Part> {
        val parent = IntArray(parts.size) { it }
        fun root(i: Int): Int {
            var r = i
            while (parent[r] != r) r = parent[r]
            var c = i
            while (parent[c] != r) {
                val n = parent[c]
                parent[c] = r
                c = n
            }
            return r
        }
        for (i in parts.indices) {
            for (j in i + 1 until parts.size) {
                if (near(parts[i].bounds, parts[j].bounds, merge)) {
                    val a = root(i)
                    val b = root(j)
                    if (a != b) parent[b] = a
                }
            }
        }
        return parts.indices.groupBy { root(it) }.values.map { group ->
            group.map { parts[it] }.reduce { a, b ->
                Part(
                    PixelRect(
                        min(a.bounds.left, b.bounds.left),
                        min(a.bounds.top, b.bounds.top),
                        max(a.bounds.right, b.bounds.right),
                        max(a.bounds.bottom, b.bounds.bottom),
                    ),
                    a.total + b.total,
                    a.bad + b.bad,
                )
            }
        }
    }

    /** True when the gap between [a] and [b] is [merge] pixels or less on both axes. */
    private fun near(a: PixelRect, b: PixelRect, merge: Int): Boolean {
        val gapX = max(0, max(a.left, b.left) - min(a.right, b.right))
        val gapY = max(0, max(a.top, b.top) - min(a.bottom, b.bottom))
        return gapX <= merge && gapY <= merge
    }

    private class Part(val bounds: PixelRect, val total: Int, val bad: Int)

    /** The most connected parts that the join step takes. More parts each count as one mark. */
    private const val MAX_PARTS: Int = 4_000

    /** A colour in CIELAB (D65). */
    private class Lab(val l: Double, val a: Double, val b: Double) {
        fun deltaE(other: Lab): Double {
            val dl = l - other.l
            val da = a - other.a
            val db = b - other.b
            return sqrt(dl * dl + da * da + db * db)
        }

        companion object {
            private const val XN = 0.95047
            private const val YN = 1.0
            private const val ZN = 1.08883
            private const val EPSILON = 216.0 / 24389.0
            private const val KAPPA = 24389.0 / 27.0

            fun of(argb: Int): Lab {
                val r = linear((argb ushr 16) and 0xFF)
                val g = linear((argb ushr 8) and 0xFF)
                val bl = linear(argb and 0xFF)
                val x = (0.4124564 * r + 0.3575761 * g + 0.1804375 * bl) / XN
                val y = (0.2126729 * r + 0.7151522 * g + 0.0721750 * bl) / YN
                val z = (0.0193339 * r + 0.1191920 * g + 0.9503041 * bl) / ZN
                val fx = f(x)
                val fy = f(y)
                val fz = f(z)
                return Lab(116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz))
            }

            private fun linear(channel: Int): Double {
                val c = channel / 255.0
                return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            }

            private fun f(t: Double): Double = if (t > EPSILON) cbrt(t) else (KAPPA * t + 16.0) / 116.0
        }
    }

    /** The ΔE (CIE76) between two ARGB colours, both made opaque over black. For tests and reports. */
    fun deltaE(first: Int, second: Int): Double = Lab.of(opaque(first)).deltaE(Lab.of(opaque(second)))
}
