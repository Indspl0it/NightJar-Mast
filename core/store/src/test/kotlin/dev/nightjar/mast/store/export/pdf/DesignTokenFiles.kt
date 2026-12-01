package dev.nightjar.mast.store.export.pdf

import java.io.File

/**
 * Reads the colour tokens of `:ui:design` as text, for tests that compare the export colours with
 * them. `:core:store` never depends on `:ui:design`, so the token source files are read from the
 * repository, with the module folder as working directory.
 */
internal object DesignTokenFiles {
    private const val THEME = "../../ui/design/src/main/kotlin/dev/nightjar/mast/ui/design/theme"
    private val TOKEN = Regex("""(\w+)\s*=\s*Color\(0x[0-9A-Fa-f]{2}([0-9A-Fa-f]{6})\)(?:\.copy\(alpha\s*=\s*([\w.]+)\))?""")
    private val CONST_ALPHA = Regex("""const\s+val\s+(\w+)\s*(?::\s*Float)?\s*=\s*([0-9.]+)f""")

    /** One palette token: opaque RGB and the alpha of a `.copy(alpha = ...)`, or 1 when it has none. */
    data class Token(val rgb: Int, val alpha: Float)

    /** RGB (no alpha byte) of each token of the dark palette. */
    fun dark(): Map<String, Int> = tokens("NjColors.kt").mapValues { it.value.rgb }

    /** RGB (no alpha byte) of each token of the light palette. */
    fun light(): Map<String, Int> = tokens("light/NjLightColors.kt").mapValues { it.value.rgb }

    /** The tokens with their alpha, of the dark palette. */
    fun darkTokens(): Map<String, Token> = tokens("NjColors.kt")

    /** The tokens with their alpha, of the light palette. */
    fun lightTokens(): Map<String, Token> = tokens("light/NjLightColors.kt")

    private fun tokens(relative: String): Map<String, Token> {
        val file = File("$THEME/$relative")
        check(file.isFile) { "Token file not found: ${file.absolutePath}" }
        val source = file.readText()
        val start = source.indexOf("NjColors(")
        val end = source.indexOf("isDark", start)
        check(start >= 0 && end > start) { "No palette in ${file.name}" }
        val consts = CONST_ALPHA.findAll(source).associate { it.groupValues[1] to it.groupValues[2].toFloat() }
        return TOKEN.findAll(source.substring(start, end)).associate { m ->
            val ref = m.groupValues[3]
            val alpha = if (ref.isEmpty()) 1f else ref.toFloatOrNull() ?: checkNotNull(consts[ref]) { "alpha $ref" }
            m.groupValues[1] to Token(m.groupValues[2].toInt(16), alpha)
        }
    }
}
