package dev.nightjar.mast.store.export.redact

import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * The pattern rules for free text in the default profile. They find identifier shapes that are not
 * the device's own identifiers, for example a number of another subscriber in a log line.
 *
 * In this order:
 * 1. A decimal number with 3 or more fraction digits and a value from -180 to 180 is a possible
 *    coordinate. It is rounded half-even to 2 fraction digits (0.01 degree).
 * 2. A run of 6 or more digits, also when single spaces or hyphens split it, becomes the mask and the
 *    last 2 digits. This covers the 14 to 16 digit identifier patterns.
 * 3. A word of 8 or more hex characters, with an optional `0x` prefix, becomes the mask and its last
 *    2 characters. The prefix stays.
 *
 * All the work is pure: the same input always gives the same output.
 */
internal object TextScrubber {

    private const val MIN_DIGITS = 6
    private const val MIN_HEX = 8
    private const val TAIL = 2
    private const val MAX_DECODE_ROUNDS = 3
    private const val DIGIT_JOINERS = " -"
    private val MAX_DEGREES = BigDecimal(180)
    private val COORDINATE = Regex("""(?<![0-9A-Za-z.])[-+]?\d{1,3}\.\d{3,40}(?![0-9.])""")
    private val ESCAPE = Regex("%[0-9A-Fa-f]{2}")

    /** [text] after the three rules. */
    fun scrub(text: String): String {
        if (text.isEmpty()) return text
        return maskHexWords(maskDigitRuns(roundCoordinates(text)))
    }

    /**
     * [text] with percent escapes decoded as UTF-8, up to three rounds for text that was encoded more
     * than one time. A byte sequence that is not valid UTF-8 becomes U+FFFD. Text without an escape
     * comes back unchanged.
     */
    fun percentDecoded(text: String): String = decode(text).first

    /**
     * [percentDecoded] and whether the decoding is complete. It is not complete when escapes are
     * still there after the last round: such text could hide anything, so the caller masks it whole.
     */
    fun decode(text: String): Pair<String, Boolean> {
        var current = text
        repeat(MAX_DECODE_ROUNDS) {
            if (!ESCAPE.containsMatchIn(current)) return current to true
            current = decodeOnce(current)
        }
        return current to !ESCAPE.containsMatchIn(current)
    }

    /** The mask and the last 2 characters of [text]. */
    fun tailMask(text: String): String = MASK + text.takeLast(TAIL)

    private fun roundCoordinates(text: String): String = COORDINATE.replace(text) { match ->
        val value = BigDecimal(match.value)
        if (value.abs() > MAX_DEGREES) match.value else value.setScale(2, RoundingMode.HALF_EVEN).toPlainString()
    }

    private fun maskDigitRuns(text: String): String {
        val out = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            if (text[index] !in '0'..'9') {
                out.append(text[index])
                index++
                continue
            }
            // Find the end of the run: digits with single joiners between them.
            var end = index
            val digits = StringBuilder()
            var scan = index
            while (scan < text.length) {
                val c = text[scan]
                if (c in '0'..'9') {
                    digits.append(c)
                    end = scan + 1
                    scan++
                } else if (c in DIGIT_JOINERS && text.getOrNull(scan + 1)?.let { it in '0'..'9' } == true) {
                    scan++
                } else {
                    break
                }
            }
            if (digits.length >= MIN_DIGITS) out.append(tailMask(digits.toString())) else out.append(text, index, end)
            index = end
        }
        return out.toString()
    }

    private fun maskHexWords(text: String): String {
        val out = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            if (!text[index].isAsciiLetterOrDigit()) {
                out.append(text[index])
                index++
                continue
            }
            var end = index
            while (end < text.length && text[end].isAsciiLetterOrDigit()) end++
            val word = text.substring(index, end)
            val prefix = if (word.length > 2 && (word.startsWith("0x") || word.startsWith("0X"))) word.take(2) else ""
            val body = word.substring(prefix.length)
            if (body.length >= MIN_HEX && body.all { it.isHexDigit() }) {
                out.append(prefix).append(tailMask(body))
            } else {
                out.append(word)
            }
            index = end
        }
        return out.toString()
    }

    private fun decodeOnce(text: String): String {
        val out = StringBuilder(text.length)
        val pending = ByteArrayOutputStream()
        var index = 0
        while (index < text.length) {
            val c = text[index]
            val hi = text.getOrNull(index + 1)?.let { Character.digit(it, 16) } ?: -1
            val lo = text.getOrNull(index + 2)?.let { Character.digit(it, 16) } ?: -1
            if (c == '%' && hi >= 0 && lo >= 0) {
                pending.write((hi shl 4) or lo)
                index += 3
            } else {
                flush(pending, out)
                out.append(c)
                index++
            }
        }
        flush(pending, out)
        return out.toString()
    }

    private fun flush(pending: ByteArrayOutputStream, out: StringBuilder) {
        if (pending.size() == 0) return
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        out.append(decoder.decode(ByteBuffer.wrap(pending.toByteArray())))
        pending.reset()
    }

    private fun Char.isAsciiLetterOrDigit(): Boolean = this in '0'..'9' || this in 'a'..'z' || this in 'A'..'Z'

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
