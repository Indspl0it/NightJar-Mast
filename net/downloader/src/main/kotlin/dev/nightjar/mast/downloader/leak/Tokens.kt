package dev.nightjar.mast.downloader.leak

import java.math.BigInteger
import java.util.Locale

/**
 * The token rules of the leak scanner. A number is matched only as a whole run of digits (decimal)
 * or hexadecimal characters, never as a part of a longer run. Leading zeros do not change a number,
 * so `004011` and `4011` are the same token.
 */
internal object Tokens {
    /** A sensitive decimal value needs at least this many significant digits. Shorter ones match by chance. */
    const val MIN_DECIMAL_DIGITS: Int = 3

    /** A hexadecimal form needs at least this many significant characters, for the same reason. */
    const val MIN_HEX_DIGITS: Int = 4

    /** The longest number that is turned into a hexadecimal form. Longer values are not identifiers. */
    const val MAX_NUMBER_DIGITS: Int = 40

    /** The longest request text that is checked. A longer text blocks the request. */
    const val MAX_TEXT_LENGTH: Int = 8192

    /** The most fraction digits that count for a coordinate. Finer digits do not change the match. */
    const val MAX_FRACTION_DIGITS: Int = 7

    private val decimalRun = Regex("[0-9]+")
    private val hexRun = Regex("[0-9A-Fa-f]+")

    /**
     * A decimal number with 1 to 3 integer digits and at least 1 fraction digit, as a whole token: not
     * part of a longer number and not the start of a version label such as `1.2.3`.
     */
    private val coordinate = Regex("(?<![0-9.])-?([0-9]{1,3})\\.([0-9]+)(?![0-9])(?!\\.[0-9])")

    /** A cell key candidate: a network type, a colon and the key characters after it. */
    private val cellKeyCandidate = Regex("(?i)(?<![a-z])(gsm|umts|lte|nr):[0-9a-z:-]{1,64}")

    /** One coordinate token: its absolute value and its number of fraction digits. */
    data class CoordinateToken(val absValue: Double, val fractionDigits: Int)

    /**
     * [run] in lower case with leading zeros removed, or `0` when it is only zeros. The same form is
     * used for decimal and hexadecimal runs.
     */
    fun normalize(run: String): String {
        val trimmed = run.trimStart('0')
        return if (trimmed.isEmpty()) "0" else trimmed.lowercase(Locale.ROOT)
    }

    /** The digits of [text], in order, without any other character. */
    fun digitsOf(text: String): String = text.filter { it in '0'..'9' }

    /** The normalized decimal form of [digits], or null when it has fewer than [MIN_DECIMAL_DIGITS] significant digits. */
    fun decimalForm(digits: String): String? {
        if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
        val form = normalize(digits)
        return if (form.length >= MIN_DECIMAL_DIGITS) form else null
    }

    /** The normalized hexadecimal form of the decimal [digits], or null when it is too short or too long. */
    fun hexForm(digits: String): String? {
        if (digits.isEmpty() || digits.length > MAX_NUMBER_DIGITS || digits.any { it !in '0'..'9' }) return null
        val form = BigInteger(digits).toString(HEX_RADIX)
        return if (form.length >= MIN_HEX_DIGITS) form else null
    }

    /** Every whole decimal run of [text]. */
    fun decimalRuns(text: String): Sequence<String> = decimalRun.findAll(text).map { it.value }

    /** Every whole hexadecimal run of [text] with at least [MIN_HEX_DIGITS] characters. */
    fun hexRuns(text: String): Sequence<String> =
        hexRun.findAll(text).map { it.value }.filter { it.length >= MIN_HEX_DIGITS }

    /** Every coordinate token of [text]. */
    fun coordinates(text: String): Sequence<CoordinateToken> = coordinate.findAll(text).mapNotNull { match ->
        val integer = match.groupValues[1]
        val fraction = match.groupValues[2].take(MAX_FRACTION_DIGITS)
        val value = "$integer.$fraction".toDoubleOrNull() ?: return@mapNotNull null
        CoordinateToken(value, fraction.length)
    }

    /**
     * Every cell key that [text] may hold, in lower case: each candidate and each shorter form of it
     * that ends before a colon, because a key can be followed by more text.
     */
    fun cellKeyCandidates(text: String): Sequence<String> = cellKeyCandidate.findAll(text).flatMap { match ->
        val candidate = match.value.lowercase(Locale.ROOT)
        val cuts = candidate.indices.filter { candidate[it] == ':' }.map { candidate.substring(0, it) }
        (cuts + candidate).asSequence()
    }

    private const val HEX_RADIX = 16
}
