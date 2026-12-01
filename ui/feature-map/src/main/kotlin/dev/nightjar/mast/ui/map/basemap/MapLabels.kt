package dev.nightjar.mast.ui.map.basemap

import java.util.Locale

/**
 * The language rule of the place names on the offline base map. It does not depend on one language.
 *
 * The vector tiles use the OpenMapTiles schema: the `name` key holds the local name (in the script of
 * the place), `name:<language>` holds a translation, and `name:latin` holds a Latin-script form.
 * Each label shows the first of these names that exists and that the map engine can draw
 * (`is-supported-script`, which grows as the engine learns to shape more scripts):
 *
 * 1. `name:<language>-<script>` of the phone language, when the language has a script (`zh-Hant`);
 * 2. `name:<language>` of the phone language;
 * 3. `name`, the local name.
 *
 * When none of them can be drawn, the label shows `name:latin`, then `name:en`, then `name`.
 *
 * The style holds the token [TOKEN] in the `text-field` of each label layer. [localized] replaces it
 * with the expression of the phone locale. A place that has no name in the phone language shows its
 * local name when the engine can draw it.
 *
 * Fonts: [FONT_STACK] lists the fonts of the glyph folder; a glyph that the first font lacks comes
 * from the next one. Ideographs, kana and hangul come from the system font ([LOCAL_IDEOGRAPH_FAMILY]).
 */
object MapLabels {
    /** The token in the `text-field` of a label layer of the style. */
    const val TOKEN: String = "@label_text"

    /** The token in the `text-font` of a label layer of the style. */
    const val FONT_TOKEN: String = "@label_font"

    /** The system font family that draws ideographs, kana and hangul on the phone. */
    const val LOCAL_IDEOGRAPH_FAMILY: String = "sans-serif"

    /**
     * The font stack of the label layers, as named in the glyph folder (`map/glyphs/<name>/`). The
     * one font covers Latin, Greek, Cyrillic, Armenian, Hebrew, Arabic, the Indic scripts, Thai,
     * Myanmar, Ethiopic and Khmer. A stack with more fonts only needs more entries here.
     */
    val FONT_STACK: List<String> = listOf("Noto Sans Regular")

    private val SAFE_KEY = Regex("[A-Za-z0-9-]{1,32}")

    /** Android language codes that OpenStreetMap writes with the current ISO 639 code. */
    private val LEGACY_LANGUAGE = mapOf("iw" to "he", "in" to "id", "ji" to "yi")

    /** The name keys to try for [locale], in order: language with script, then language. */
    fun nameKeys(locale: Locale): List<String> {
        val raw = locale.language.lowercase(Locale.ROOT)
        val language = LEGACY_LANGUAGE[raw] ?: raw
        if (!SAFE_KEY.matches(language)) return emptyList()
        val script = locale.script
        val keys = ArrayList<String>(2)
        if (script.isNotEmpty() && SAFE_KEY.matches(script)) keys += "name:$language-$script"
        keys += "name:$language"
        return keys
    }

    /**
     * The `text-field` expression of [locale], as JSON: a `case` over the name keys. A key counts
     * when the tile has it and the engine can draw its script. The last branch is the Latin fallback.
     *
     * With [shapedScripts] true, a font face draws every script that the engine test
     * `is-supported-script` rejects, so the test is left out and a key counts when the tile has it.
     */
    fun expression(locale: Locale, shapedScripts: Boolean = false): String {
        val keys = nameKeys(locale) + "name"
        val branches = keys.joinToString(", ") { key ->
            val drawable = "[\"!\", ${hasNoGlyphs(key)}]"
            val test = if (shapedScripts) {
                "[\"all\", [\"has\", \"$key\"], $drawable]"
            } else {
                "[\"all\", [\"has\", \"$key\"], [\"is-supported-script\", [\"to-string\", [\"get\", \"$key\"]]], $drawable]"
            }
            "$test, [\"get\", \"$key\"]"
        }
        // The last name is the local name. When it is in a script with no glyphs, the label has no text
        // and so is left out: an empty box or a missing glyph is worse than no label.
        val local = "[\"case\", [\"all\", [\"has\", \"name\"], [\"!\", ${hasNoGlyphs("name")}]], [\"get\", \"name\"], \"\"]"
        val fallback = (LATIN_FALLBACK.map { "[\"get\", \"$it\"]" } + local)
            .joinToString(prefix = "[\"coalesce\", ", postfix = "]", separator = ", ")
        return "[\"case\", $branches, $fallback]"
    }

    /**
     * Ranges of code points that the map cannot draw: no font face covers them and the glyph files
     * have no range for them. These are Syriac, Thaana and N'Ko (U+0700-07FF, which are right to left,
     * so a font face would draw them in the wrong order), Canadian syllabics and Mongolian. A name
     * that starts in one of these ranges is not shown.
     */
    val NO_GLYPH_RANGES: List<IntRange> = listOf(0x0700..0x07FF, 0x1400..0x167F, 0x1800..0x18AF)

    /**
     * True when the name under [key] starts in a range of [NO_GLYPH_RANGES]. The style has no script
     * test except `is-supported-script`, so this compares the name with the range edges as strings
     * (code point order). A name that starts with a Latin digit or a space and then holds such a
     * script is not caught; place names that mix scripts start in their own script.
     */
    private fun hasNoGlyphs(key: String): String {
        val name = "[\"to-string\", [\"get\", \"$key\"]]"
        val tests = NO_GLYPH_RANGES.joinToString(", ") { r ->
            "[\"all\", [\">=\", $name, \"${unicodeEscape(r.first)}\"], [\"<\", $name, \"${unicodeEscape(r.last + 1)}\"]]"
        }
        return "[\"any\", $tests]"
    }

    private fun unicodeEscape(codePoint: Int): String = "\\u%04x".format(codePoint)

    /** The names for a label whose own names the engine cannot draw: Latin, then English. */
    private val LATIN_FALLBACK: List<String> = listOf("name:latin", "name:en")

    /**
     * [style] with the expression of [locale] and the font stack in every label layer, and the faces
     * of [faces] as the root key `font-faces`. A style that has its own `font-faces` keeps it. The
     * style template has no letter spacing in any label, because spacing breaks shaped runs.
     */
    fun localized(style: String, locale: Locale, faces: FontFaceSet = FontFaceSet.NONE): String {
        val shaped = faces.faces.isNotEmpty() && faces.coversGatedScripts
        val text = style
            .replace("\"$TOKEN\"", expression(locale, shapedScripts = shaped))
            .replace("\"$FONT_TOKEN\"", fontStackJson())
        return withFontFaces(text, faces)
    }

    /** The root key `font-faces` for the font of [FONT_STACK], as JSON. Empty when there is no face. */
    internal fun fontFacesJson(faces: FontFaceSet): String {
        if (faces.faces.isEmpty()) return ""
        val entries = faces.faces.joinToString(", ") { face ->
            val ranges = face.ranges.joinToString(", ") { "\"${escape(it)}\"" }
            "{\"url\": \"${escape(face.url)}\", \"unicode-range\": [$ranges]}"
        }
        return "\"font-faces\": {\"${escape(FONT_STACK.first())}\": [$entries]}"
    }

    private fun withFontFaces(style: String, faces: FontFaceSet): String {
        val json = fontFacesJson(faces)
        if (json.isEmpty() || style.contains("\"font-faces\"")) return style
        val open = style.indexOf('{')
        if (open < 0) return style
        return style.substring(0, open + 1) + json + "," + style.substring(open + 1)
    }

    private fun escape(text: String): String {
        val out = StringBuilder(text.length)
        for (c in text) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c.code < 0x20 -> out.append("\\u%04x".format(c.code))
                else -> out.append(c)
            }
        }
        return out.toString()
    }

    internal fun fontStackJson(): String = FONT_STACK.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
}
