package dev.nightjar.mast.research.testrule.corpus

/**
 * A small strict JSON reader for the label files of a corpus trace, and a string escaper for the
 * report export. It reads objects, arrays, strings, numbers, true, false and null. It never throws:
 * a bad document gives [JsonResult.Invalid] with the character offset.
 */
internal object MiniJson {
    /** The deepest nesting accepted. */
    const val MAX_DEPTH: Int = 32

    /** The longest document accepted, in characters. */
    const val MAX_CHARS: Int = 4 * 1024 * 1024

    fun parse(text: String): JsonResult {
        if (text.length > MAX_CHARS) return JsonResult.Invalid(0, "The file is too large.")
        val reader = Reader(text)
        return try {
            reader.skipSpace()
            val value = reader.value(0)
            reader.skipSpace()
            if (reader.pos != text.length) {
                JsonResult.Invalid(reader.pos, "Unexpected text after the end.")
            } else {
                JsonResult.Ok(value)
            }
        } catch (error: JsonError) {
            JsonResult.Invalid(error.offset, error.reason)
        }
    }

    /** [text] as a JSON string literal, with quotes. */
    fun quote(text: String): String = buildString(text.length + 2) {
        append('"')
        for (c in text) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    private class JsonError(val offset: Int, val reason: String) : Exception(reason)

    private class Reader(private val s: String) {
        var pos = 0

        fun skipSpace() {
            while (pos < s.length && s[pos] in " \t\r\n") pos++
        }

        fun value(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw JsonError(pos, "The nesting is too deep.")
            if (pos >= s.length) throw JsonError(pos, "The file ends too early.")
            return when (val c = s[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else throw JsonError(pos, "Unexpected character.")
            }
        }

        private fun obj(depth: Int): Map<String, Any?> {
            pos++
            val out = LinkedHashMap<String, Any?>()
            skipSpace()
            if (peek() == '}') {
                pos++
                return out
            }
            while (true) {
                skipSpace()
                if (peek() != '"') throw JsonError(pos, "A key must be a string.")
                val key = str()
                skipSpace()
                expect(':')
                skipSpace()
                if (out.containsKey(key)) throw JsonError(pos, "The key \"$key\" appears twice.")
                out[key] = value(depth + 1)
                skipSpace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return out
                    }
                    else -> throw JsonError(pos, "Expected a comma or a closing brace.")
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            pos++
            val out = ArrayList<Any?>()
            skipSpace()
            if (peek() == ']') {
                pos++
                return out
            }
            while (true) {
                skipSpace()
                out += value(depth + 1)
                skipSpace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return out
                    }
                    else -> throw JsonError(pos, "Expected a comma or a closing bracket.")
                }
            }
        }

        private fun str(): String {
            pos++
            val out = StringBuilder()
            while (true) {
                if (pos >= s.length) throw JsonError(pos, "A string has no end.")
                val c = s[pos++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> out.append(escape())
                    c < ' ' -> throw JsonError(pos - 1, "A string holds a control character.")
                    else -> out.append(c)
                }
            }
        }

        private fun escape(): Char {
            if (pos >= s.length) throw JsonError(pos, "A string has no end.")
            return when (val c = s[pos++]) {
                '"' -> '"'
                '\\' -> '\\'
                '/' -> '/'
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    if (pos + HEX_DIGITS > s.length) throw JsonError(pos, "A unicode escape is too short.")
                    val code = s.substring(pos, pos + HEX_DIGITS).toIntOrNull(HEX_RADIX)
                        ?: throw JsonError(pos, "A unicode escape is not hexadecimal.")
                    pos += HEX_DIGITS
                    code.toChar()
                }
                else -> throw JsonError(pos - 1, "Unknown escape \\$c.")
            }
        }

        private fun num(): Number {
            val start = pos
            if (peek() == '-') pos++
            while (pos < s.length && s[pos] in "0123456789.eE+-") pos++
            val text = s.substring(start, pos)
            val fraction = text.any { it == '.' || it == 'e' || it == 'E' }
            return if (fraction) {
                text.toDoubleOrNull()?.takeIf { it.isFinite() } ?: throw JsonError(start, "A number is not valid.")
            } else {
                text.toLongOrNull() ?: throw JsonError(start, "A number is not valid or too large.")
            }
        }

        private fun word(word: String, result: Any?): Any? {
            if (!s.startsWith(word, pos)) throw JsonError(pos, "Unexpected character.")
            pos += word.length
            return result
        }

        private fun expect(c: Char) {
            if (peek() != c) throw JsonError(pos, "Expected '$c'.")
            pos++
        }

        private fun peek(): Char? = s.getOrNull(pos)
    }

    private const val HEX_DIGITS = 4
    private const val HEX_RADIX = 16
}

/** The result of [MiniJson.parse]. */
internal sealed interface JsonResult {
    data class Ok(val value: Any?) : JsonResult

    /** [offset] is the character position of the problem. */
    data class Invalid(val offset: Int, val reason: String) : JsonResult
}
