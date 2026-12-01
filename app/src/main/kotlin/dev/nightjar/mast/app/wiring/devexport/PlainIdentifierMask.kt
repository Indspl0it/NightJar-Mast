package dev.nightjar.mast.app.wiring.devexport

/**
 * Masks values in the plaintext copy that look like an identifier, in place:
 * - a run of exactly 15 digits (an IMSI or an IMEI);
 * - a run of 19 or 20 digits that starts with 89 (an ICCID);
 * - a run of 8 to 15 digits right after a `+` (an MSISDN in international form).
 *
 * The rule is the same as the identifier scan of the developer export, so a masked copy passes the
 * scan. Each masked run keeps its length and its last [KEEP_DIGITS] digits; the other digits become
 * `*`. The length stays the same, so the structure of a binary value (for example a protobuf body)
 * stays valid.
 */
internal object PlainIdentifierMask {
    /** The digits at the end of a masked run that stay readable. */
    const val KEEP_DIGITS: Int = 4

    private const val IMSI_DIGITS = 15
    private const val ICCID_MIN = 19
    private const val ICCID_MAX = 20
    private const val MSISDN_MIN = 8
    private const val MSISDN_MAX = 15
    private const val ZERO = '0'.code
    private const val NINE = '9'.code
    private const val EIGHT = '8'.code
    private const val PLUS = '+'.code
    private const val STAR = '*'.code

    /** The text [value] with each identifier run masked, and the number of masked runs. */
    fun maskText(value: String): Pair<String, Int> {
        val chars = CharArray(value.length) { value[it] }
        val masked = mask(chars.size, { chars[it].code }) { chars[it] = '*' }
        return (if (masked == 0) value else String(chars)) to masked
    }

    /** Masks each identifier run of ASCII digits in [bytes], in place. Returns the number of masked runs. */
    fun maskBytes(bytes: ByteArray): Int = mask(bytes.size, { bytes[it].toInt() and BYTE_MASK }) { bytes[it] = STAR.toByte() }

    private inline fun mask(size: Int, codeAt: (Int) -> Int, star: (Int) -> Unit): Int {
        var masked = 0
        var start = -1
        var i = 0
        while (i <= size) {
            val digit = i < size && codeAt(i) in ZERO..NINE
            if (digit) {
                if (start < 0) start = i
            } else if (start >= 0) {
                val length = i - start
                val plus = start > 0 && codeAt(start - 1) == PLUS
                if (isIdentifier(length, codeAt(start), if (length > 1) codeAt(start + 1) else -1, plus)) {
                    for (j in start until i - KEEP_DIGITS) star(j)
                    masked++
                }
                start = -1
            }
            i++
        }
        return masked
    }

    private fun isIdentifier(length: Int, first: Int, second: Int, plus: Boolean): Boolean {
        if (length == IMSI_DIGITS) return true
        if (length in ICCID_MIN..ICCID_MAX && first == EIGHT && second == NINE) return true
        return plus && length in MSISDN_MIN..MSISDN_MAX
    }

    private const val BYTE_MASK = 0xFF
}
