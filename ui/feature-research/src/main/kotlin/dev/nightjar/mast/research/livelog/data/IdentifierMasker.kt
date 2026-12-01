package dev.nightjar.mast.research.livelog.data

/**
 * Masks identifiers in research text: IMSI, IMEI, ICCID and MSISDN.
 *
 * - Every run of 10 or more digits has its middle 5 digits replaced by `•`.
 * - On a line that names mmgsdi (the SIM manager), every run of 10 or more hex digits is masked
 *   the same way, because these lines carry the IMSI and ICCID as hex.
 *
 * Times print as ISO text, so a timestamp is not a long digit run. The masker never makes text
 * longer or shorter, so columns stay aligned.
 */
object IdentifierMasker {
    /** The shortest digit run that counts as an identifier. */
    const val MIN_RUN: Int = 10

    /** The number of masked digits in the middle of a run. */
    const val MASKED: Int = 5

    const val MASK_CHAR: Char = '•'

    private val digitRun = Regex("""\d{$MIN_RUN,}""")
    private val hexRun = Regex("""(?i)(?<![0-9a-z])[0-9a-f]{$MIN_RUN,}(?![0-9a-z])""")
    private const val SIM_MANAGER = "mmgsdi"

    fun mask(text: String): String {
        var out = digitRun.replace(text) { maskRun(it.value) }
        if (out.contains(SIM_MANAGER, ignoreCase = true)) {
            out = hexRun.replace(out) { maskRun(it.value) }
        }
        return out
    }

    private fun maskRun(run: String): String {
        val start = (run.length - MASKED) / 2
        val builder = StringBuilder(run)
        for (index in start until start + MASKED) builder.setCharAt(index, MASK_CHAR)
        return builder.toString()
    }
}
