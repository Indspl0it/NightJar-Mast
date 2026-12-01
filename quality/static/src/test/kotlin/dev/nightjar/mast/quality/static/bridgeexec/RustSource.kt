package dev.nightjar.mast.quality.static.bridgeexec

/**
 * Removes comments and the contents of string and character literals from Rust source.
 *
 * Every removed character becomes a space, and line breaks stay, so offsets and line numbers in
 * the result match the input. The scanner then looks only at code, so a ban word inside a doc
 * comment or a test string does not count as a use.
 *
 * Handled: line comments, nested block comments, plain and byte strings with escapes, raw strings
 * with any number of hashes (`r"..."`, `r#"..."#`, `br##"..."##`), character literals with
 * escapes, and lifetimes (which stay as code). An unterminated comment or literal blanks the rest
 * of the file. That is the safe direction for a file that does not compile anyway.
 */
internal object RustSource {

    fun codeOnly(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            val rawQuote = rawStringStart(source, i)
            val next = when {
                source.startsWith("//", i) -> lineComment(source, i)
                source.startsWith("/*", i) -> blockComment(source, i)
                rawQuote >= 0 -> rawString(source, rawQuote)
                source[i] == '"' -> quoted(source, i + 1)
                source[i] == 'b' && source.startsWith("b\"", i) && !identChar(source, i - 1) ->
                    quoted(source, i + 2)
                source[i] == '\'' -> charLiteralEnd(source, i)
                else -> -1
            }
            if (next < 0) {
                out.append(source[i])
                i++
            } else {
                blank(source, i, next, out)
                i = next
            }
        }
        return out.toString()
    }

    /** Line number (1-based) of an offset. */
    fun lineOf(text: String, offset: Int): Int {
        var line = 1
        val end = offset.coerceIn(0, text.length)
        for (k in 0 until end) {
            if (text[k] == '\n') line++
        }
        return line
    }

    private fun blank(source: String, from: Int, to: Int, out: StringBuilder) {
        for (k in from until to) {
            out.append(if (source[k] == '\n') '\n' else ' ')
        }
    }

    private fun lineComment(source: String, start: Int): Int {
        val end = source.indexOf('\n', start)
        return if (end < 0) source.length else end
    }

    private fun blockComment(source: String, start: Int): Int {
        var depth = 0
        var i = start
        while (i < source.length) {
            when {
                source.startsWith("/*", i) -> {
                    depth++
                    i += 2
                }
                source.startsWith("*/", i) -> {
                    depth--
                    i += 2
                    if (depth == 0) return i
                }
                else -> i++
            }
        }
        return source.length
    }

    /**
     * Start of a raw string: `r` or `br`, then zero or more `#`, then `"`. Returns the offset of
     * the opening quote, or -1. The `r` must not end an identifier (as in `for"`, which is not
     * valid Rust, or `bar"`).
     */
    private fun rawStringStart(source: String, i: Int): Int {
        if (identChar(source, i - 1)) return -1
        val afterPrefix = when {
            source.startsWith("br", i) -> i + 2
            source.startsWith("r", i) -> i + 1
            else -> return -1
        }
        var k = afterPrefix
        while (k < source.length && source[k] == '#') k++
        return if (k < source.length && source[k] == '"') k else -1
    }

    private fun rawString(source: String, quote: Int): Int {
        val hashes = quote - (source.lastIndexOf('r', quote) + 1)
        val closing = "\"" + "#".repeat(hashes)
        val end = source.indexOf(closing, quote + 1)
        return if (end < 0) source.length else end + closing.length
    }

    private fun quoted(source: String, bodyStart: Int): Int {
        var i = bodyStart
        while (i < source.length) {
            when (source[i]) {
                '\\' -> i += 2
                '"' -> return i + 1
                else -> i++
            }
        }
        return source.length
    }

    /**
     * End of a character literal that starts at [start], or -1 when the quote starts a lifetime
     * or a label (`'a`, `'static`, `'outer:`). A literal is an escape or one character, then a
     * closing quote.
     */
    private fun charLiteralEnd(source: String, start: Int): Int {
        val body = start + 1
        if (body >= source.length) return -1
        if (source[body] == '\\') {
            val close = source.indexOf('\'', body + 2)
            val newline = source.indexOf('\n', body)
            return if (close < 0 || (newline in 0 until close)) -1 else close + 1
        }
        val codePoint = source.codePointAt(body)
        val after = body + Character.charCount(codePoint)
        return if (after < source.length && source[after] == '\'') after + 1 else -1
    }

    private fun identChar(source: String, i: Int): Boolean =
        i >= 0 && i < source.length && (source[i].isLetterOrDigit() || source[i] == '_')
}
