package dev.nightjar.mast.enforcement.descriptor

/**
 * A quick check of YAML text before the YAML library reads it: how deep the flow collections
 * (`[...]` and `{...}`) nest. The YAML library has no nesting limit, so the loader rejects very
 * deep nesting here, before the library can use up its stack.
 *
 * The scan counts `[` and `{` and subtracts `]` and `}` outside quoted scalars and comments. A
 * quote starts a quoted scalar only at the start of a token (after the line start, a space, a
 * tab or one of `[ { , :`), so an apostrophe inside a word such as `don't` is not a quote and
 * cannot hide the brackets after it. A comment starts at `#` at the line start or after a space
 * or a tab. The check can count too high only for brackets in plain or block scalar text, which
 * descriptors do not nest deeply. It never counts too low for real flow collections.
 *
 * The analyzer loader has the same check. Core modules do not depend on each other, so each one
 * keeps its own copy.
 */
internal object ActionYamlFlowDepth {
    /** The deepest flow nesting that the loader accepts. */
    const val MAX_DEPTH: Int = 64

    /**
     * The result of [scan].
     *
     * @property maxDepth The deepest flow nesting found.
     * @property lineOfMax The line (counted from 1) where [maxDepth] was first reached, or 0 when
     *   there is no flow collection.
     */
    data class Result(val maxDepth: Int, val lineOfMax: Int)

    /**
     * Scans [text]. It stops early when the depth is more than [limit], so a hostile file costs
     * no more than the characters up to that point.
     */
    fun scan(text: String, limit: Int = MAX_DEPTH): Result {
        var depth = 0
        var maxDepth = 0
        var lineOfMax = 0
        var line = 1
        var i = 0
        var previous = '\n'
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\n' -> line++
                c == '#' && (previous == '\n' || previous == ' ' || previous == '\t') -> {
                    // A comment runs to the end of the line. The newline is handled by the loop.
                    while (i + 1 < text.length && text[i + 1] != '\n') i++
                }
                (c == '"' || c == '\'') && startsToken(previous) -> {
                    val end = endOfQuoted(text, i, c)
                    for (j in i + 1 until end) if (text[j] == '\n') line++
                    i = end
                }
                c == '[' || c == '{' -> {
                    depth++
                    if (depth > maxDepth) {
                        maxDepth = depth
                        lineOfMax = line
                        if (maxDepth > limit) return Result(maxDepth, lineOfMax)
                    }
                }
                c == ']' || c == '}' -> if (depth > 0) depth--
            }
            previous = if (i < text.length) text[i] else c
            i++
        }
        return Result(maxDepth, lineOfMax)
    }

    private fun startsToken(previous: Char): Boolean =
        previous == '\n' || previous == '\r' || previous == ' ' || previous == '\t' ||
            previous == '[' || previous == '{' || previous == ',' || previous == ':'

    // Returns the index of the closing quote, or the last index of the text when the scalar is
    // not closed. In a double-quoted scalar a backslash escapes the next character. In a
    // single-quoted scalar two quotes stand for one quote.
    private fun endOfQuoted(text: String, start: Int, quote: Char): Int {
        var j = start + 1
        while (j < text.length) {
            val c = text[j]
            if (quote == '"' && c == '\\') {
                j += 2
                continue
            }
            if (c == quote) {
                if (quote == '\'' && j + 1 < text.length && text[j + 1] == '\'') {
                    j += 2
                    continue
                }
                return j
            }
            j++
        }
        return text.length - 1
    }
}
