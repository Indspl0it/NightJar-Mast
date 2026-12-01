package dev.nightjar.mast.store.export.redact

import dev.nightjar.mast.store.export.chain.ChainHash
import java.math.BigInteger

/**
 * Finds the own identifiers of the device in text and bytes and replaces them.
 *
 * Forms in text:
 * - the decimal digits, also when up to two spaces, hyphens, dots, slashes or brackets split them,
 *   and the digits without leading zeros (the integer form);
 * - hex text (any letter case) of the number value and of each byte form below.
 *
 * Forms in bytes:
 * - ASCII decimal digits and ASCII hex text of the number value;
 * - the number value as big-endian and little-endian bytes;
 * - BCD with swapped nibbles (the SIM and signalling form) and BCD with plain nibbles, both from the
 *   first digit and from the second digit. The second form covers the signalling identity, whose first
 *   byte holds the first digit next to the identity type. A BCD form covers the complete digit pairs
 *   only, so at most the one digit after the last pair stays.
 *
 * All the work is pure: the same input always gives the same output.
 */
internal class OwnIdentifierMatcher(identifiers: OwnIdentifiers) {

    private class TextForm(val text: String, val mask: String)

    private class ByteForm(val bytes: ByteArray, val asciiDigits: Boolean)

    private val entries = identifiers.entries
    private val textForms: List<TextForm>
    private val byteForms: List<ByteForm>

    /** The texts that [redactHexNibbles] looks for in hex, longest first. */
    private val nibbleNeedles: List<String>
    /** Each identifier by its digits, and by its digits without leading zeros (its integer form). */
    private val byNumber: Map<String, OwnIdentifier> = LinkedHashMap<String, OwnIdentifier>().apply {
        // The map's own `entries` would shadow the property inside apply, so name the outer one.
        for (entry in this@OwnIdentifierMatcher.entries) {
            putIfAbsent(entry.digits, entry)
            val trimmed = entry.digits.trimStart('0')
            if (trimmed.length >= MIN_NUMBER_DIGITS) putIfAbsent(trimmed, entry)
        }
    }

    init {
        val texts = ArrayList<TextForm>()
        val bytes = ArrayList<ByteForm>()
        for (entry in entries) {
            val d = entry.digits
            val value = BigInteger(d)
            val valueHex = value.toString(HEX_RADIX)
            val binary = unsigned(value)
            bytes += ByteForm(d.toByteArray(Charsets.US_ASCII), asciiDigits = true)
            if (valueHex.length >= MIN_HEX_TEXT) {
                bytes += ByteForm(valueHex.toByteArray(Charsets.US_ASCII), asciiDigits = false)
                bytes += ByteForm(valueHex.uppercase().toByteArray(Charsets.US_ASCII), asciiDigits = false)
            }
            val binaryForms = listOf(
                binary,
                binary.reversedArray(),
                bcd(d, swapped = true),
                bcd(d.drop(1), swapped = true),
                bcd(d, swapped = false),
                bcd(d.drop(1), swapped = false),
            )
            for (form in binaryForms) {
                if (form.size >= MIN_BINARY) bytes += ByteForm(form, asciiDigits = false)
            }
            val hexTexts = (listOf(valueHex) + binaryForms.filter { it.size >= MIN_BINARY }.map { ChainHash.toHex(it) })
                .filter { it.length >= MIN_HEX_TEXT && it != d }
                .distinct()
            for (hex in hexTexts) texts += TextForm(hex, entry.mask)
        }
        textForms = texts.sortedByDescending { it.text.length }
        nibbleNeedles = (entries.map { it.digits } + textForms.map { it.text.lowercase() })
            .distinct()
            .sortedByDescending { it.length }
        byteForms = bytes.distinctBy { ChainHash.toHex(it.bytes) + it.asciiDigits }.sortedByDescending { it.bytes.size }
    }

    /** True when there is no identifier to search for. */
    val isEmpty: Boolean get() = entries.isEmpty()

    /**
     * The identifier whose integer value equals [value] (or minus [value]), or null. Leading zeros of
     * the identifier do not count, because an integer cannot hold them.
     */
    fun matchNumber(value: Long): OwnIdentifier? = byNumber[value.toString().trimStart('-')]

    /** [text] with every own identifier replaced by its mask. */
    fun redactText(text: String): String {
        if (entries.isEmpty() || text.isEmpty()) return text
        val spans = ArrayList<Span>()
        decimalSpans(text, spans)
        for (form in textForms) {
            var from = 0
            while (from <= text.length - form.text.length) {
                val at = indexOfIgnoreCase(text, form.text, from)
                if (at < 0) break
                spans += Span(at, at + form.text.length, form.mask)
                from = at + form.text.length
            }
        }
        return applySpans(text, spans)
    }

    /**
     * Overwrites every own identifier in [bytes]. An ASCII decimal match keeps its last 2 digits and
     * gets `*` for the others. Every other match becomes `0xFF` bytes. Returns the number of matches.
     */
    fun redactBytes(bytes: ByteArray): Int {
        if (entries.isEmpty()) return 0
        var count = 0
        for (form in byteForms) {
            var from = 0
            while (true) {
                val at = indexOf(bytes, form.bytes, from)
                if (at < 0) break
                val end = at + form.bytes.size
                if (form.asciiDigits) {
                    for (i in at until end - TAIL) bytes[i] = ASCII_STAR
                } else {
                    for (i in at until end) bytes[i] = FILL
                }
                count++
                from = end
            }
        }
        return count
    }

    /**
     * Lower-case hex text after [redactBytes]: replaces the decimal digits and the hex text forms that
     * still occur at an odd nibble offset with `f`. The text stays valid hex of the same length.
     */
    fun redactHexNibbles(hex: String): Pair<String, Int> {
        if (entries.isEmpty()) return hex to 0
        val out = StringBuilder(hex)
        var count = 0
        for (needle in nibbleNeedles) {
            var from = 0
            while (true) {
                val at = out.indexOf(needle, from)
                if (at < 0) break
                for (i in at until at + needle.length) out.setCharAt(i, 'f')
                count++
                from = at + needle.length
            }
        }
        return out.toString() to count
    }

    /**
     * Overwrites own identifiers written as text inside [bytes]: the ISO-8859-1 view (one byte per
     * character) and the UTF-16 views (little-endian and big-endian, from an even and an odd byte),
     * with up to two separators between digits, as in [redactText]. Each digit of a match except the
     * last 2 becomes `*` in the encoding of its view. Returns the number of matches.
     */
    fun redactByteText(bytes: ByteArray): Int {
        if (entries.isEmpty()) return 0
        var count = redactView(bytes, width = 1, offset = 0, bigEndian = false)
        for (offset in 0..1) {
            count += redactView(bytes, width = 2, offset = offset, bigEndian = false)
            count += redactView(bytes, width = 2, offset = offset, bigEndian = true)
        }
        return count
    }

    private fun redactView(bytes: ByteArray, width: Int, offset: Int, bigEndian: Boolean): Int {
        if (offset >= bytes.size) return 0
        val length = (bytes.size - offset) / width
        val chars = CharArray(length) { i ->
            val at = offset + i * width
            val first = bytes[at].toInt() and BYTE_MASK
            if (width == 1) {
                first.toChar()
            } else {
                val second = bytes[at + 1].toInt() and BYTE_MASK
                (if (bigEndian) (first shl 8) or second else (second shl 8) or first).toChar()
            }
        }
        val spans = ArrayList<Span>()
        decimalSpans(String(chars), spans)
        // Spans that overlap (for example an identifier and its form without leading zeros) count once.
        spans.sortWith(compareBy<Span> { it.start }.thenByDescending { it.end })
        var matches = 0
        var coveredEnd = -1
        for (span in spans) {
            if (span.start >= coveredEnd) matches++
            if (span.end > coveredEnd) coveredEnd = span.end
            // Keep the last 2 digits of the match, as the masks in text do.
            var kept = 0
            for (i in span.end - 1 downTo span.start) {
                if (chars[i] in '0'..'9' && kept < TAIL) {
                    kept++
                    continue
                }
                chars[i] = '*'
                val at = offset + i * width
                when {
                    width == 1 -> bytes[at] = ASCII_STAR
                    bigEndian -> {
                        bytes[at] = 0
                        bytes[at + 1] = ASCII_STAR
                    }
                    else -> {
                        bytes[at] = ASCII_STAR
                        bytes[at + 1] = 0
                    }
                }
            }
        }
        return matches
    }

    private data class Span(val start: Int, val end: Int, val mask: String)

    /** Adds the spans of decimal matches. A digit group may hold up to two separators between digits. */
    private fun decimalSpans(text: String, spans: MutableList<Span>) {
        val positions = ArrayList<Int>()
        // The index runs one past the end so that the last group is flushed.
        for (index in 0..text.length) {
            val c = text.getOrNull(index)
            val last = positions.lastOrNull()
            if (c != null && c in '0'..'9') {
                // Every character since the last digit is a separator, and there are at most two.
                val joins = last != null && index - last - 1 <= MAX_GAP
                if (last != null && !joins) {
                    groupSpans(text, positions, spans)
                    positions.clear()
                }
                positions += index
            } else if (last != null && (index - last > MAX_GAP || c == null || c !in DIGIT_SEPARATORS)) {
                // Too many characters after the last digit, or a character that is not a separator.
                groupSpans(text, positions, spans)
                positions.clear()
            }
        }
    }

    private fun groupSpans(text: String, positions: List<Int>, spans: MutableList<Span>) {
        val digits = String(CharArray(positions.size) { text[positions[it]] })
        for ((needle, entry) in byNumber) {
            var from = 0
            while (true) {
                val at = digits.indexOf(needle, from)
                if (at < 0) break
                val last = at + needle.length - 1
                spans += Span(positions[at], positions[last] + 1, entry.mask)
                from = last + 1
            }
        }
    }

    companion object {
        private const val HEX_RADIX = 16
        private const val MIN_HEX_TEXT = 8
        private const val MIN_BINARY = 4
        private const val TAIL = 2
        private const val ASCII_STAR: Byte = 0x2A
        private const val FILL: Byte = -1
        private const val DIGIT_SEPARATORS = " -./()"
        private const val MAX_GAP = 2
        private const val BYTE_MASK = 0xFF
        private const val MIN_NUMBER_DIGITS = 6

        /**
         * Replaces each span with its mask. Spans that overlap become one span, with the mask of
         * the longest part.
         */
        private fun applySpans(text: String, spans: List<Span>): String {
            if (spans.isEmpty()) return text
            val sorted = spans.sortedWith(compareBy<Span> { it.start }.thenByDescending { it.end })
            val out = StringBuilder(text.length)
            var cursor = 0
            var i = 0
            while (i < sorted.size) {
                var start = sorted[i].start
                var end = sorted[i].end
                var best = sorted[i]
                var j = i + 1
                while (j < sorted.size && sorted[j].start < end) {
                    val next = sorted[j]
                    if (next.end - next.start > best.end - best.start) best = next
                    if (next.end > end) end = next.end
                    j++
                }
                if (start < cursor) start = cursor
                out.append(text, cursor, start)
                out.append(best.mask)
                cursor = end
                i = j
            }
            out.append(text, cursor, text.length)
            return out.toString()
        }

        private fun indexOfIgnoreCase(text: String, needle: String, from: Int): Int {
            var at = from
            while (at <= text.length - needle.length) {
                if (text.regionMatches(at, needle, 0, needle.length, ignoreCase = true)) return at
                at++
            }
            return -1
        }

        private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
            if (needle.isEmpty()) return -1
            var at = from
            outer@ while (at <= haystack.size - needle.size) {
                for (k in needle.indices) {
                    if (haystack[at + k] != needle[k]) {
                        at++
                        continue@outer
                    }
                }
                return at
            }
            return -1
        }

        /** The magnitude of [value] as big-endian bytes, without a sign byte. */
        private fun unsigned(value: BigInteger): ByteArray {
            val raw = value.toByteArray()
            return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        }

        /** The complete digit pairs of [digits] as BCD bytes. */
        internal fun bcd(digits: String, swapped: Boolean): ByteArray {
            val pairs = digits.length / 2
            return ByteArray(pairs) { i ->
                val first = digits[2 * i] - '0'
                val second = digits[2 * i + 1] - '0'
                (if (swapped) (second shl 4) or first else (first shl 4) or second).toByte()
            }
        }
    }
}
