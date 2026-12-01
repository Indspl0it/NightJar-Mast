package dev.nightjar.mast.dal.registry.probe.checks

/**
 * Makes technical text safe for a probe report.
 *
 * The probe report goes to the Health screen, the compatibility matrix and the porting kit, so it
 * must never carry an identifier. [clean] keeps printable ASCII only, masks every run of
 * [MIN_MASKED_DIGITS] or more digits (a subscriber identity, a device identity, a card number or a
 * phone number is such a run) and bounds the length.
 */
internal object Evidence {
    /** The longest text that [clean] returns. */
    const val MAX_CHARS: Int = 120

    /** A digit run of this length or more is masked. */
    const val MIN_MASKED_DIGITS: Int = 10

    /** The digits that a masked run keeps at its end. */
    private const val KEPT_DIGITS: Int = 4

    /** The input that [clean] reads. More is dropped before masking, far behind [MAX_CHARS]. */
    private const val MAX_INPUT_CHARS: Int = MAX_CHARS * 4

    private const val ELLIPSIS: String = "..."

    /** The mark that replaces the hidden part of a long digit run. */
    const val MASK: String = "***..."

    /**
     * Returns [text] as printable ASCII with long digit runs masked and at most [MAX_CHARS]
     * characters, or null when [text] is null or has no printable content.
     */
    fun clean(text: String?): String? {
        if (text == null) return null
        val printable = buildString {
            for (c in text) {
                if (length >= MAX_INPUT_CHARS) break
                append(if (c in ' '..'~') c else '?')
            }
        }.trim()
        if (printable.isEmpty() || printable.all { it == '?' }) return null
        // Mask before the cut: a cut first could shorten a long run below the mask length. A run
        // that the input bound cuts lies far behind MAX_CHARS, so the final cut drops it.
        val masked = maskDigitRuns(printable)
        return if (masked.length <= MAX_CHARS) masked else masked.take(MAX_CHARS - ELLIPSIS.length) + ELLIPSIS
    }

    /** Like [clean], but returns [fallback] when [clean] returns null. */
    fun cleanOr(text: String?, fallback: String): String = clean(text) ?: fallback

    /** Replaces each run of [MIN_MASKED_DIGITS] or more digits with [MASK] and its last digits. */
    fun maskDigitRuns(text: String): String {
        val out = StringBuilder(text.length)
        var runStart = -1
        for (i in 0..text.length) {
            val isDigit = i < text.length && text[i] in '0'..'9'
            if (isDigit) {
                if (runStart < 0) runStart = i
                continue
            }
            if (runStart >= 0) {
                val run = text.substring(runStart, i)
                out.append(if (run.length >= MIN_MASKED_DIGITS) MASK + run.takeLast(KEPT_DIGITS) else run)
                runStart = -1
            }
            if (i < text.length) out.append(text[i])
        }
        return out.toString()
    }

    /** The longest radio interface API name that a report keeps. */
    const val MAX_API_NAME_CHARS: Int = 64

    private const val ASCII_LIMIT: Int = 128

    /**
     * True when [name] is a radio interface API name that a report may keep: 1 to
     * [MAX_API_NAME_CHARS] ASCII letters, digits, `_` or `.`, and no run of [MIN_MASKED_DIGITS]
     * or more digits, so that no identifier can pass as a name.
     */
    fun isValidApiName(name: String): Boolean = name.length in 1..MAX_API_NAME_CHARS &&
        name.all { (it.isLetterOrDigit() && it.code < ASCII_LIMIT) || it == '_' || it == '.' } &&
        maskDigitRuns(name) == name

    /** A short name for an exception, for evidence text. It never includes the message. */
    fun errorName(e: Throwable): String = e::class.simpleName ?: "exception"
}
