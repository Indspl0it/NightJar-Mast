package dev.nightjar.mast.store.export.chain

/** Raised when text is not valid JSON for the export chain. */
class JsonParseException(message: String, val offset: Int) : Exception("$message at offset $offset")

/**
 * Strict JSON parser. It rejects duplicate keys, raw control characters in strings, lone
 * surrogates, trailing text and nesting deeper than 32 levels. It accepts integers only: a
 * number with a fraction or exponent is a fault.
 */
object JsonParser {
    private const val MAX_DEPTH = 32

    /** Parses one complete JSON value. Throws [JsonParseException] on any fault. */
    fun parse(text: String): JsonValue {
        val reader = Reader(text)
        reader.skipSpace()
        val value = reader.readValue(0)
        reader.skipSpace()
        if (!reader.atEnd()) reader.fail("Unexpected text after the value")
        return value
    }

    private class Reader(private val text: String) {
        private var pos = 0

        fun atEnd() = pos >= text.length

        fun fail(message: String): Nothing = throw JsonParseException(message, pos)

        fun skipSpace() {
            while (pos < text.length && text[pos] in " \t\n\r") pos++
        }

        private fun peek(): Char? = text.getOrNull(pos)

        private fun isDigit(c: Char?) = c != null && c in '0'..'9'

        fun readValue(depth: Int): JsonValue {
            if (depth > MAX_DEPTH) fail("Nesting is too deep")
            val c = peek() ?: fail("Unexpected end of text")
            return when {
                c == '{' -> readObject(depth)
                c == '[' -> readArray(depth)
                c == '"' -> JsonString(readString())
                c == '-' || isDigit(c) -> readNumber()
                text.startsWith("true", pos) -> {
                    pos += 4
                    JsonBool(true)
                }
                text.startsWith("false", pos) -> {
                    pos += 5
                    JsonBool(false)
                }
                text.startsWith("null", pos) -> {
                    pos += 4
                    JsonNull
                }
                else -> fail("Unexpected character")
            }
        }

        private fun readObject(depth: Int): JsonValue {
            pos++
            val fields = linkedMapOf<String, JsonValue>()
            skipSpace()
            if (peek() == '}') {
                pos++
                return JsonObject(fields)
            }
            while (true) {
                skipSpace()
                if (peek() != '"') fail("Expected a key")
                val key = readString()
                if (fields.containsKey(key)) fail("Duplicate key")
                skipSpace()
                if (peek() != ':') fail("Expected a colon")
                pos++
                skipSpace()
                fields[key] = readValue(depth + 1)
                skipSpace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonObject(fields)
                    }
                    else -> fail("Expected a comma or a closing brace")
                }
            }
        }

        private fun readArray(depth: Int): JsonValue {
            pos++
            val items = mutableListOf<JsonValue>()
            skipSpace()
            if (peek() == ']') {
                pos++
                return JsonArray(items)
            }
            while (true) {
                skipSpace()
                items += readValue(depth + 1)
                skipSpace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JsonArray(items)
                    }
                    else -> fail("Expected a comma or a closing bracket")
                }
            }
        }

        private fun readString(): String {
            pos++
            val out = StringBuilder()
            while (true) {
                val c = peek() ?: fail("Unterminated string")
                pos++
                when {
                    c == '"' -> break
                    c < ' ' -> {
                        pos--
                        fail("Raw control character in string")
                    }
                    c == '\\' -> out.append(readEscape())
                    else -> out.append(c)
                }
            }
            checkSurrogates(out)
            return out.toString()
        }

        private fun readEscape(): Char {
            val e = peek() ?: fail("Unterminated escape")
            pos++
            return when (e) {
                '"' -> '"'
                '\\' -> '\\'
                '/' -> '/'
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    if (pos + 4 > text.length) fail("Short unicode escape")
                    val hex = text.substring(pos, pos + 4)
                    if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) fail("Bad unicode escape")
                    pos += 4
                    hex.toInt(16).toChar()
                }
                else -> {
                    pos--
                    fail("Unknown escape")
                }
            }
        }

        private fun checkSurrogates(s: CharSequence) {
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c.isHighSurrogate()) {
                    if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) fail("Lone surrogate in string")
                    i++
                } else if (c.isLowSurrogate()) {
                    fail("Lone surrogate in string")
                }
                i++
            }
        }

        private fun skipDigits() {
            while (isDigit(peek())) pos++
        }

        private fun readNumber(): JsonValue {
            val start = pos
            if (peek() == '-') pos++
            if (peek() == '0') {
                pos++
            } else if (isDigit(peek())) {
                skipDigits()
            } else {
                fail("Bad number")
            }
            if (peek() == '.' || peek() == 'e' || peek() == 'E') fail("Numbers must be integers")
            val token = text.substring(start, pos)
            val long = token.toLongOrNull() ?: fail("Integer is too large")
            if (long !in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER) fail("Integer is outside the exact JSON range")
            return JsonInt(long)
        }
    }
}
