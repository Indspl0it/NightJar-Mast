package dev.nightjar.mast.quality.static.hardban

/**
 * Prepares source text for a pattern scan.
 *
 * Comments become spaces, so a comment that names a banned command (for example "never send a
 * peek") is not a finding. String literals stay, because a banned path in a string is code. Line
 * breaks stay, so line numbers do not change.
 *
 * The lexer knows the forms that Rust, Kotlin, Java, C and protobuf share: line comments, block
 * comments (nested, as Rust and Kotlin allow), string literals with escapes, Kotlin raw strings
 * with three quotes, Rust raw strings (`r"..."` and `r#"..."#`) and character literals. A Rust
 * lifetime (`'a`) is not a character literal and stays as it is.
 */
internal object SourceText {

    private const val QUOTE = '"'
    private const val APOSTROPHE = '\''
    private const val BACKSLASH = '\\'

    /** Returns [text] with every comment replaced by spaces. Line breaks are kept. */
    fun stripComments(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val next = when {
                text.startsWith("//", i) -> blankUntil(text, i, lineEnd(text, i), out)
                text.startsWith("/" + "*", i) -> blankUntil(text, i, blockCommentEnd(text, i), out)
                text.startsWith("\"\"\"", i) -> copyUntil(text, i, rawKotlinStringEnd(text, i), out)
                isRustRawStringStart(text, i) -> copyUntil(text, i, rustRawStringEnd(text, i), out)
                text[i] == QUOTE -> copyUntil(text, i, quotedEnd(text, i, QUOTE), out)
                text[i] == APOSTROPHE && charLiteralEnd(text, i) > 0 ->
                    copyUntil(text, i, charLiteralEnd(text, i), out)
                else -> {
                    out.append(text[i])
                    i + 1
                }
            }
            i = next
        }
        return out.toString()
    }

    /**
     * Returns [text] up to the Rust unit-test module: the first `#[cfg(test)]` line that is
     * followed by a `mod` line. Code after it is test code. The project keeps unit-test modules
     * at the end of the file. When there is no such module, the whole text is returned.
     */
    fun withoutRustTestModule(text: String): String {
        val match = RUST_TEST_MODULE.find(text) ?: return text
        // Only the end is cut, so the line numbers before the cut do not change.
        return text.substring(0, match.range.first)
    }

    private val RUST_TEST_MODULE =
        Regex("""(?m)^[ \t]*#\[cfg\(test\)][ \t]*\r?\n[ \t]*(pub(\([a-z]+\))?[ \t]+)?mod[ \t]""")

    private fun lineEnd(text: String, from: Int): Int {
        val end = text.indexOf('\n', from)
        return if (end < 0) text.length else end
    }

    // Returns the index after the closing mark of the block comment that starts at [from].
    // An unclosed comment runs to the end of the text.
    private fun blockCommentEnd(text: String, from: Int): Int {
        var depth = 0
        var i = from
        while (i < text.length) {
            when {
                text.startsWith("/" + "*", i) -> {
                    depth++
                    i += 2
                }
                text.startsWith("*" + "/", i) -> {
                    depth--
                    i += 2
                    if (depth == 0) return i
                }
                else -> i++
            }
        }
        return text.length
    }

    private fun rawKotlinStringEnd(text: String, from: Int): Int {
        val close = text.indexOf("\"\"\"", from + 3)
        if (close < 0) return text.length
        // A raw string can end with more than three quotes: the extra quotes are content.
        var end = close + 3
        while (end < text.length && text[end] == QUOTE) end++
        return end
    }

    private fun isRustRawStringStart(text: String, at: Int): Boolean {
        if (text[at] != 'r') return false
        if (at > 0 && (text[at - 1].isLetterOrDigit() || text[at - 1] == '_')) return false
        var i = at + 1
        while (i < text.length && text[i] == '#') i++
        return i < text.length && text[i] == QUOTE
    }

    private fun rustRawStringEnd(text: String, from: Int): Int {
        var i = from + 1
        var hashes = 0
        while (i < text.length && text[i] == '#') {
            hashes++
            i++
        }
        val close = QUOTE + "#".repeat(hashes)
        val end = text.indexOf(close, i + 1)
        return if (end < 0) text.length else end + close.length
    }

    // Returns the index after the closing [quote] of the literal that starts at [from]. A literal
    // that is not closed on its line ends at the line end, so one bad quote cannot hide the rest
    // of the file.
    private fun quotedEnd(text: String, from: Int, quote: Char): Int {
        var i = from + 1
        while (i < text.length) {
            when (text[i]) {
                BACKSLASH -> i += 2
                quote -> return i + 1
                '\n' -> return i
                else -> i++
            }
        }
        return text.length
    }

    // Returns the index after a character literal at [from], or 0 when the apostrophe starts a
    // Rust lifetime or label instead.
    private fun charLiteralEnd(text: String, from: Int): Int {
        val first = from + 1
        if (first >= text.length) return 0
        if (text[first] == BACKSLASH) {
            val close = text.indexOf(APOSTROPHE, first + 2)
            // Escapes are short: \n, \x7f, \u{10FFFF}, ￿.
            return if (close in (first + 2)..(first + 11) && '\n' !in text.substring(first, close)) close + 1 else 0
        }
        val afterOne = first + Character.charCount(text.codePointAt(first))
        return if (afterOne < text.length && text[afterOne] == APOSTROPHE) afterOne + 1 else 0
    }

    private fun blankUntil(text: String, from: Int, end: Int, out: StringBuilder): Int {
        for (k in from until end) out.append(if (text[k] == '\n' || text[k] == '\r') text[k] else ' ')
        return end
    }

    private fun copyUntil(text: String, from: Int, end: Int, out: StringBuilder): Int {
        out.append(text, from, end)
        return end
    }
}
