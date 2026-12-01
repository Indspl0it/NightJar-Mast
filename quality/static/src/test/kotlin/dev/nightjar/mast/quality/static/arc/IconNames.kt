package dev.nightjar.mast.quality.static.arc

import dev.nightjar.mast.quality.static.hardban.SourceText
import dev.nightjar.mast.quality.static.structure.SourceTree
import dev.nightjar.mast.quality.static.structure.StructureFinding

/**
 * Every icon name that UI code passes as a text literal is a name that the bundled symbol font
 * holds. A name outside the font draws the fallback "help" icon, which looks like a missing icon.
 *
 * The scan reads the literal names at `NjRowLead("…")`, `NjSymbol(name = "…")`, `NjSymbol("…")` and
 * `icon = "…"` in the production code of `:app` and `:ui:*`. A name that comes from data or a
 * variable is not seen here: the fallback still keeps it from drawing as plain text.
 */
internal object IconNames {
    private const val SYMBOLS = "ui/design/src/main/kotlin/dev/nightjar/mast/ui/design/icon/NjSymbols.kt"
    private val SOURCE = Regex("""^((?:ui/[^/]+)|app|oem/[^/]+)/src/main/.+\.kt$""")
    private val USE = Regex(
        """(?:NjRowLead\(\s*|NjSymbol\(\s*(?:name\s*=\s*)?|\bicon\s*=\s*)"([a-z][a-z0-9_]*)"""",
    )
    private val NAME = Regex(""""([a-z][a-z0-9_]*)"""")

    /** The names that the font holds, read from the symbol list in [SYMBOLS]. */
    fun fontNames(tree: SourceTree): Set<String> {
        val text = tree.read(SYMBOLS) ?: return emptySet()
        val start = text.indexOf("val names")
        val end = text.indexOf("FALLBACK", start)
        if (start < 0 || end < 0) return emptySet()
        return NAME.findAll(text.substring(start, end)).map { it.groupValues[1] }.toSet()
    }

    fun findings(tree: SourceTree, names: Set<String> = fontNames(tree)): List<StructureFinding> {
        val out = mutableListOf<StructureFinding>()
        for (path in tree.paths) {
            if (path == SYMBOLS || SOURCE.matchEntire(path) == null) continue
            val text = tree.read(path) ?: continue
            val code = SourceText.stripComments(text)
            for (match in USE.findAll(code)) {
                val name = match.groupValues[1]
                if (name in names) continue
                val line = code.substring(0, match.range.first).count { it == '\n' } + 1
                out += StructureFinding(
                    "$path:$line",
                    "icon \"$name\" is not in the symbol font. Use a name from NjSymbols.names",
                )
            }
        }
        return out
    }
}
