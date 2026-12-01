package dev.nightjar.mast.hook.entry

/**
 * A small strict JSON reader for the generated scope data. The hook runs inside other processes and
 * takes no JSON library, so this reads only what the data needs. It never throws: a text that is not
 * valid JSON, or that nests deeper than [MAX_DEPTH], gives null.
 *
 * Objects become [Map] (the last value of a repeated key wins), arrays become [List], strings
 * become [String], numbers become [Double], and `true` and `false` become [Boolean]. `null` becomes
 * a [JsonNull] marker so a value is never confused with a missing key.
 */
internal object ScopeJson {
    /** The deepest nesting of arrays and objects that is read. */
    const val MAX_DEPTH: Int = 8

    /** The value `null` in a JSON text. */
    object JsonNull

    /** The value of [text], or null when [text] is not one valid JSON value. */
    fun parse(text: String): Any? = try {
        val reader = Reader(text)
        val value = reader.value(0)
        reader.skipSpace()
        if (reader.atEnd()) value else null
    } catch (_: RuntimeException) {
        // A bad text throws IllegalArgumentException; a text that ends early can throw an index error.
        null
    }

    private class Reader(private val text: String) {
        private var at = 0

        fun atEnd(): Boolean = at >= text.length

        fun skipSpace() {
            while (at < text.length && text[at] in " \t\r\n") at++
        }

        fun value(depth: Int): Any {
            require(depth <= MAX_DEPTH) { "too deep" }
            skipSpace()
            require(at < text.length) { "end" }
            return when (val c = text[at]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> string()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", JsonNull)
                else -> {
                    require(c == '-' || c in '0'..'9') { "unexpected character" }
                    number()
                }
            }
        }

        private fun word(word: String, result: Any): Any {
            require(text.startsWith(word, at)) { "bad word" }
            at += word.length
            return result
        }

        private fun number(): Double {
            val start = at
            while (at < text.length && (text[at] in '0'..'9' || text[at] in "+-.eE")) at++
            return requireNotNull(text.substring(start, at).toDoubleOrNull()) { "bad number" }
        }

        private fun string(): String {
            require(text[at] == '"') { "no quote" }
            at++
            val out = StringBuilder()
            while (true) {
                require(at < text.length) { "unterminated string" }
                val c = text[at++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> out.append(escape())
                    c < ' ' -> throw IllegalArgumentException("control character")
                    else -> out.append(c)
                }
            }
        }

        private fun escape(): Char {
            require(at < text.length) { "unterminated escape" }
            return when (val c = text[at++]) {
                '"', '\\', '/' -> c
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    require(at + 4 <= text.length) { "short unicode escape" }
                    val code = requireNotNull(text.substring(at, at + 4).toIntOrNull(16)) { "bad unicode escape" }
                    at += 4
                    code.toChar()
                }
                else -> throw IllegalArgumentException("bad escape")
            }
        }

        private fun arr(depth: Int): List<Any> {
            at++
            val out = ArrayList<Any>()
            skipSpace()
            if (peek() == ']') {
                at++
                return out
            }
            while (true) {
                out += value(depth + 1)
                skipSpace()
                when (next()) {
                    ',' -> Unit
                    ']' -> return out
                    else -> throw IllegalArgumentException("bad array")
                }
            }
        }

        private fun obj(depth: Int): Map<String, Any> {
            at++
            val out = LinkedHashMap<String, Any>()
            skipSpace()
            if (peek() == '}') {
                at++
                return out
            }
            while (true) {
                skipSpace()
                val key = string()
                skipSpace()
                require(next() == ':') { "no colon" }
                out[key] = value(depth + 1)
                skipSpace()
                when (next()) {
                    ',' -> Unit
                    '}' -> return out
                    else -> throw IllegalArgumentException("bad object")
                }
            }
        }

        private fun peek(): Char? = text.getOrNull(at)

        private fun next(): Char? = text.getOrNull(at)?.also { at++ }
    }
}
