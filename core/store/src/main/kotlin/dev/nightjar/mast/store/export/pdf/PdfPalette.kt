package dev.nightjar.mast.store.export.pdf

/**
 * The colours of the PDF summary, one opaque ARGB value per [PdfInk].
 *
 * They come from the light `:root` block of the summary style sheet (`export/summary.css`), the
 * same tokens that the HTML summary uses, so the two files show the same colours. The build writes
 * that style sheet from the `:ui:design` colour tokens (task `generateSummaryCss`), so no colour value
 * is written by hand here or in the style sheet. Paper is light, so the dark block is not used.
 */
class PdfPalette private constructor(private val colours: Map<PdfInk, Int>) {

    /** The opaque ARGB colour of [ink]. */
    fun argb(ink: PdfInk): Int = colours.getValue(ink)

    companion object {
        private val ROOT_BLOCK = Regex(":root\\s*\\{([^}]*)\\}")
        private val TOKEN = Regex("--([a-z0-9-]+)\\s*:\\s*#([0-9A-Fa-f]{6})\\s*;")
        private const val OPAQUE: Int = 0xFF shl 24

        /**
         * The palette of the first `:root` block of [css], the light one.
         *
         * @throws IllegalArgumentException when the block is missing or lacks a colour of a role.
         */
        fun fromCss(css: String): PdfPalette {
            val block = ROOT_BLOCK.find(css)?.groupValues?.get(1)
            requireNotNull(block) { "The summary style sheet has no :root block" }
            val tokens = TOKEN.findAll(block).associate { it.groupValues[1] to it.groupValues[2] }
            val colours = PdfInk.entries.associateWith { ink ->
                val hex = tokens[ink.token]
                requireNotNull(hex) { "The summary style sheet has no colour --${ink.token}" }
                OPAQUE or hex.toInt(HEX_RADIX)
            }
            return PdfPalette(colours)
        }

        private const val HEX_RADIX = 16
    }
}
