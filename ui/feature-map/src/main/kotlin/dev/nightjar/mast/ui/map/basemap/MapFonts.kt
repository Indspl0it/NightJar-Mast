package dev.nightjar.mast.ui.map.basemap

import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.SystemFonts
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A script that the map draws with a system font. [probes] are code points that the font must have. */
data class LabelScript(val code: String, val ranges: List<IntRange>, val probes: List<Int>) {
    /** The unicode-range values of the style, for example `U+0900-097F`. */
    fun rangeTexts(): List<String> = ranges.map { "U+%04X-%04X".format(it.first, it.last) }
}

/**
 * The scripts that the map draws through `font-faces`. Every script here is written left to right.
 * Arabic, Hebrew, Syriac, Thaana and N'Ko are not here: a right to left run in a font face is drawn
 * in the wrong order (maplibre-native 4513), so those scripts stay on the glyph files.
 */
object LabelScripts {
    val ALL: List<LabelScript> = listOf(
        LabelScript("Deva", listOf(0x0900..0x097F, 0xA8E0..0xA8FF, 0x1CD0..0x1CFF), listOf(0x0915, 0x093E)),
        LabelScript("Beng", listOf(0x0980..0x09FF), listOf(0x0995, 0x09BE)),
        LabelScript("Guru", listOf(0x0A00..0x0A7F), listOf(0x0A15, 0x0A3E)),
        LabelScript("Gujr", listOf(0x0A80..0x0AFF), listOf(0x0A95, 0x0ABE)),
        LabelScript("Orya", listOf(0x0B00..0x0B7F), listOf(0x0B15, 0x0B3E)),
        LabelScript("Taml", listOf(0x0B80..0x0BFF), listOf(0x0B95, 0x0BBE)),
        LabelScript("Telu", listOf(0x0C00..0x0C7F), listOf(0x0C15, 0x0C3E)),
        LabelScript("Knda", listOf(0x0C80..0x0CFF), listOf(0x0C95, 0x0CBE)),
        LabelScript("Mlym", listOf(0x0D00..0x0D7F), listOf(0x0D15, 0x0D3E)),
        LabelScript("Sinh", listOf(0x0D80..0x0DFF), listOf(0x0D9A, 0x0DCF)),
        LabelScript("Thai", listOf(0x0E00..0x0E7F), listOf(0x0E01, 0x0E31)),
        LabelScript("Laoo", listOf(0x0E80..0x0EFF), listOf(0x0E81, 0x0EB1)),
        LabelScript("Tibt", listOf(0x0F00..0x0FFF), listOf(0x0F40, 0x0F71)),
        LabelScript("Mymr", listOf(0x1000..0x109F, 0xA9E0..0xA9FF, 0xAA60..0xAA7F), listOf(0x1000, 0x102C)),
        LabelScript("Khmr", listOf(0x1780..0x17FF, 0x19E0..0x19FF), listOf(0x1780, 0x17B6)),
        LabelScript("Tfng", listOf(0x2D30..0x2D7F), listOf(0x2D30, 0x2D31)),
    )

    /**
     * The scripts that the engine test `is-supported-script` rejects. The label rule may skip that
     * test only when a face exists for every one of them.
     */
    val GATED: Set<String> = setOf(
        "Deva", "Beng", "Guru", "Gujr", "Orya", "Taml", "Telu", "Knda", "Mlym", "Sinh", "Tibt", "Mymr", "Khmr",
    )

    fun byCode(code: String): LabelScript? = ALL.firstOrNull { it.code == code }
}

/** One font file of the phone, with the scripts that it covers. */
data class FontCandidate(
    val path: String,
    val ttcIndex: Int,
    val italic: Boolean,
    val weight: Int,
    val scripts: Set<String>,
)

/** One face of the style: a font file and the unicode ranges that it draws. */
data class FontFace(val url: String, val ranges: List<String>)

/** The faces that [FontFaces.build] chose and the scripts they cover. */
data class FontFaceSet(val faces: List<FontFace>, val scripts: Set<String>) {
    /** True when a face exists for every script that the engine test rejects. */
    val coversGatedScripts: Boolean get() = scripts.containsAll(LabelScripts.GATED)

    companion object {
        val NONE = FontFaceSet(emptyList(), emptySet())
    }
}

/** Chooses the faces from the font files of the phone. Pure, for tests. */
object FontFaces {
    private const val REGULAR_WEIGHT = 400

    /**
     * For each script, the font file that covers it with the weight nearest to 400. Files that are
     * not `.ttf` or `.otf`, that are in a collection (not index 0), or that are italic are skipped.
     * A file that serves several scripts becomes one face with all their ranges. The result is
     * sorted, so the same input always gives the same style.
     */
    fun build(candidates: List<FontCandidate>): FontFaceSet {
        val usable = candidates.filter { c ->
            !c.italic && c.ttcIndex == 0 && c.scripts.isNotEmpty() && c.path.isNotEmpty() &&
                (c.path.endsWith(".ttf", ignoreCase = true) || c.path.endsWith(".otf", ignoreCase = true))
        }
        val byPath = sortedMapOf<String, MutableList<LabelScript>>()
        val covered = sortedSetOf<String>()
        for (script in LabelScripts.ALL) {
            val best = usable
                .filter { script.code in it.scripts }
                .sortedWith(compareBy({ kotlin.math.abs(it.weight - REGULAR_WEIGHT) }, { it.weight }, { it.path }))
                .firstOrNull() ?: continue
            byPath.getOrPut(best.path) { mutableListOf() } += script
            covered += script.code
        }
        val faces = byPath.map { (path, scripts) ->
            FontFace(url = fileUrl(path), ranges = scripts.flatMap { it.rangeTexts() })
        }
        return FontFaceSet(faces, covered)
    }

    /** The `file://` URL of an absolute path. */
    internal fun fileUrl(path: String): String {
        val slash = path.replace('\\', '/')
        return "file://" + if (slash.startsWith("/")) slash else "/$slash"
    }
}

/** The font files of the phone. Behind an interface, so tests use a fake. */
fun interface SystemFontSource {
    suspend fun candidates(): List<FontCandidate>
}

/**
 * Reads the system fonts of Android. A font file is matched to a script by testing whether it has
 * the glyphs of that script, never by its name, so a phone of any OEM works.
 */
class AndroidSystemFontSource(private val io: CoroutineDispatcher = Dispatchers.IO) : SystemFontSource {

    override suspend fun candidates(): List<FontCandidate> = withContext(io) {
        val fonts = try {
            SystemFonts.getAvailableFonts()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptySet<Font>()
        }
        fonts.mapNotNull { font -> candidateOf(font) }
    }

    private fun candidateOf(font: Font): FontCandidate? = try {
        val file = font.file
        if (file == null || !file.isFile || !file.canRead()) {
            null
        } else {
            FontCandidate(
                path = file.absolutePath,
                ttcIndex = font.ttcIndex,
                italic = font.style.slant != android.graphics.fonts.FontStyle.FONT_SLANT_UPRIGHT,
                weight = font.style.weight,
                scripts = scriptsOf(font),
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** The scripts for which the font has every probe glyph. The font alone is tested, with no fallback. */
    private fun scriptsOf(font: Font): Set<String> {
        val typeface = Typeface.CustomFallbackBuilder(FontFamily.Builder(font).build()).build()
        val paint = Paint().apply { this.typeface = typeface }
        return LabelScripts.ALL
            .filter { script -> script.probes.all { paint.hasGlyph(String(Character.toChars(it))) } }
            .mapTo(sortedSetOf()) { it.code }
    }
}

/** The font faces of this process. The phone fonts do not change until an update, so it reads once. */
object SystemFontFaces {
    private val lock = Mutex()
    @Volatile
    private var cached: FontFaceSet? = null

    /** The faces. The first call reads the fonts; later calls return the same set. */
    suspend fun load(source: SystemFontSource = AndroidSystemFontSource()): FontFaceSet {
        cached?.let { return it }
        return lock.withLock {
            cached ?: FontFaces.build(source.candidates()).also { cached = it }
        }
    }
}
