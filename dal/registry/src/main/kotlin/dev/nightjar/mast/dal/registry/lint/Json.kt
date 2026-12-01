package dev.nightjar.mast.dal.registry.lint

import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * A parsed JSON value.
 *
 * The device-profile linter and the profile loader both read profile and F3-map files with
 * [JsonParser]. It is strict and bounded, because a research-mode import is untrusted input.
 */
public sealed interface JsonValue

/** A JSON object. [members] keeps the keys in file order. Keys are unique: the parser refuses repeats. */
public data class JsonObject(val members: Map<String, JsonValue>) : JsonValue {
    public operator fun get(key: String): JsonValue? = members[key]
}

/** A JSON array. */
public data class JsonArray(val items: List<JsonValue>) : JsonValue

/** A JSON string, with escapes decoded. It never contains a lone surrogate. */
public data class JsonString(val value: String) : JsonValue

/**
 * A JSON number, kept as its source text so that no precision is lost.
 *
 * [asLong] is the value when it is a whole number that fits in a [Long], also when it is written
 * with a fraction or an exponent (`1.0` and `1e3` are whole, as in JSON Schema). Otherwise null.
 */
public data class JsonNumber(val text: String) : JsonValue {
    public val asLong: Long? get() = wholeLongOrNull(text)

    private companion object {
        private val LONG_MIN = BigDecimal(Long.MIN_VALUE)
        private val LONG_MAX = BigDecimal(Long.MAX_VALUE)

        fun wholeLongOrNull(token: String): Long? {
            if (token.none { it == '.' || it == 'e' || it == 'E' }) return token.toLongOrNull()
            val decimal = try {
                BigDecimal(token)
            } catch (e: NumberFormatException) {
                return null
            }
            if (decimal < LONG_MIN || decimal > LONG_MAX) return null
            return try {
                decimal.longValueExact()
            } catch (e: ArithmeticException) {
                null
            }
        }
    }
}

/** A JSON `true` or `false`. */
public data class JsonBoolean(val value: Boolean) : JsonValue

/** The JSON `null`. */
public data object JsonNull : JsonValue

/**
 * The bounds of one parse. Every bound is at least 1.
 *
 * @property maxBytes The largest input, in UTF-8 bytes.
 * @property maxDepth The deepest nesting of objects and arrays. A top-level object is depth 1.
 * @property maxStringChars The longest string or key, in UTF-16 chars, after escapes are decoded.
 * @property maxValues The most values in one document, all levels together.
 * @property maxNumberChars The longest number token.
 */
public data class JsonLimits(
    val maxBytes: Int = DEFAULT_MAX_BYTES,
    val maxDepth: Int = DEFAULT_MAX_DEPTH,
    val maxStringChars: Int = DEFAULT_MAX_STRING_CHARS,
    val maxValues: Int = DEFAULT_MAX_VALUES,
    val maxNumberChars: Int = DEFAULT_MAX_NUMBER_CHARS,
) {
    init {
        require(maxBytes > 0 && maxDepth > 0 && maxStringChars > 0 && maxValues > 0 && maxNumberChars > 0) {
            "Every JSON limit must be at least 1."
        }
    }

    public companion object {
        /** 256 KiB. The largest F3 map (1024 rules) is far smaller. */
        public const val DEFAULT_MAX_BYTES: Int = 256 * 1024

        /** Profiles and F3 maps need fewer than ten levels. */
        public const val DEFAULT_MAX_DEPTH: Int = 32
        public const val DEFAULT_MAX_STRING_CHARS: Int = 4096
        public const val DEFAULT_MAX_VALUES: Int = 65_536
        public const val DEFAULT_MAX_NUMBER_CHARS: Int = 40

        /** The most digits in an exponent. It keeps `1e999999999` out of number conversion. */
        public const val MAX_EXPONENT_DIGITS: Int = 3
    }
}

/** Why a parse failed. */
public enum class JsonErrorKind {
    /** The bytes are not valid UTF-8, or the file starts with a byte order mark. */
    ENCODING,

    /** A bound in [JsonLimits] is exceeded. */
    LIMIT,

    /** An object has the same key two or more times. */
    DUPLICATE_KEY,

    /** Any other syntax error. */
    SYNTAX,
}

/**
 * A parse error. [line] and [column] are one-based positions in the decoded text, or 0 when the
 * error is about the whole file (size, encoding). [pointer] is the JSON Pointer of the value that
 * the parser was reading (for a repeated key: the pointer of that key), or the empty string.
 */
public class JsonParseException(
    public val kind: JsonErrorKind,
    public val reason: String,
    public val line: Int,
    public val column: Int,
    public val pointer: String,
) : Exception(if (line > 0) "$reason (line $line, column $column)" else reason)

/**
 * Strict, bounded JSON parser (RFC 8259). The one JSON parser for device profiles and F3 maps.
 *
 * It refuses:
 * - input over [JsonLimits.maxBytes] bytes, bytes that are not valid UTF-8, a byte order mark;
 * - repeated object keys;
 * - lone UTF-16 surrogates, raw or escaped, and control characters inside strings;
 * - strings, numbers, nesting or value counts over the other [JsonLimits];
 * - comments, trailing commas, single quotes, leading zeros, NaN, Infinity, text after the value.
 *
 * Recursion depth is bounded by [JsonLimits.maxDepth], so a hostile file cannot exhaust the stack.
 * The parser has no state between calls and is safe to share between threads.
 */
public class JsonParser(public val limits: JsonLimits = JsonLimits()) {

    /** Parses UTF-8 [bytes]. Throws [JsonParseException] on any error. */
    public fun parse(bytes: ByteArray): JsonValue {
        if (bytes.size > limits.maxBytes) {
            throw JsonParseException(
                JsonErrorKind.LIMIT,
                "The file has ${bytes.size} bytes. The limit is ${limits.maxBytes}.",
                0,
                0,
                "",
            )
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            throw JsonParseException(JsonErrorKind.ENCODING, "The file is not valid UTF-8.", 0, 0, "")
        }
        return parseDecoded(text)
    }

    /**
     * Parses [text] with the same rules as [parse] for bytes. The byte limit applies to the UTF-8
     * size of [text]. A lone surrogate in [text] is refused, so it cannot hide behind the encoding.
     */
    public fun parse(text: String): JsonValue {
        val size = utf8Size(text)
        if (size > limits.maxBytes) {
            throw JsonParseException(
                JsonErrorKind.LIMIT,
                "The file has $size bytes. The limit is ${limits.maxBytes}.",
                0,
                0,
                "",
            )
        }
        return parseDecoded(text)
    }

    private fun parseDecoded(text: String): JsonValue {
        if (text.startsWith(BYTE_ORDER_MARK)) {
            throw JsonParseException(JsonErrorKind.ENCODING, "The file starts with a byte order mark.", 1, 1, "")
        }
        return Cursor(text, limits).parseDocument()
    }

    /** UTF-8 size of [text]. Each surrogate char counts 2 bytes (a pair is 4). Stops once over the limit. */
    private fun utf8Size(text: String): Long {
        var size = 0L
        for (c in text) {
            size += when {
                c.code < 0x80 -> 1

                c.code < 0x800 -> 2

                Character.isSurrogate(c) -> 2

                // a valid pair is 4 bytes, 2 per char
                else -> 3
            }
            if (size > limits.maxBytes) return size
        }
        return size
    }

    private class Cursor(private val text: String, private val limits: JsonLimits) {
        private var pos = 0
        private var values = 0

        fun parseDocument(): JsonValue {
            skipWhitespace()
            if (pos >= text.length) fail("The file contains no JSON value.", "")
            val value = parseValue(depth = 0, pointer = "")
            skipWhitespace()
            if (pos < text.length) fail("Unexpected text after the JSON value.", "")
            return value
        }

        /** [depth] is the number of containers around this value. */
        private fun parseValue(depth: Int, pointer: String): JsonValue {
            values++
            if (values > limits.maxValues) {
                fail("The file has more than ${limits.maxValues} values.", pointer, JsonErrorKind.LIMIT)
            }
            skipWhitespace()
            if (pos >= text.length) fail("The JSON value ends too early.", pointer)
            return when (val c = text[pos]) {
                '{' -> parseObject(depth + 1, pointer)

                '[' -> parseArray(depth + 1, pointer)

                '"' -> JsonString(parseString(pointer))

                't' -> parseLiteral("true", JsonBoolean(true), pointer)

                'f' -> parseLiteral("false", JsonBoolean(false), pointer)

                'n' -> parseLiteral("null", JsonNull, pointer)

                else -> if (c == '-' || c in '0'..'9') {
                    parseNumber(pointer)
                } else {
                    fail("Unexpected character '${printable(c)}'.", pointer)
                }
            }
        }

        private fun checkDepth(depth: Int, pointer: String) {
            if (depth > limits.maxDepth) {
                fail("The JSON nesting is deeper than ${limits.maxDepth} levels.", pointer, JsonErrorKind.LIMIT)
            }
        }

        private fun parseObject(depth: Int, pointer: String): JsonObject {
            checkDepth(depth, pointer)
            pos++ // '{'
            val members = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return JsonObject(members)
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("An object key must be a string in double quotes.", pointer)
                val keyStart = pos
                val key = parseString(pointer)
                val childPointer = JsonPointer.child(pointer, key)
                if (key in members) {
                    pos = keyStart
                    val message = "The key \"${printableKey(key)}\" occurs more than once."
                    fail(message, childPointer, JsonErrorKind.DUPLICATE_KEY)
                }
                skipWhitespace()
                if (peek() != ':') fail("A colon must follow the object key.", childPointer)
                pos++
                members[key] = parseValue(depth, childPointer)
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++

                    '}' -> {
                        pos++
                        return JsonObject(members)
                    }

                    else -> fail("A comma or a closing brace must follow the object member.", pointer)
                }
            }
        }

        private fun parseArray(depth: Int, pointer: String): JsonArray {
            checkDepth(depth, pointer)
            pos++ // '['
            val items = ArrayList<JsonValue>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return JsonArray(items)
            }
            while (true) {
                items.add(parseValue(depth, JsonPointer.child(pointer, items.size)))
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++

                    ']' -> {
                        pos++
                        return JsonArray(items)
                    }

                    else -> fail("A comma or a closing bracket must follow the array item.", pointer)
                }
            }
        }

        private fun parseString(pointer: String): String {
            pos++ // opening quote
            val out = StringBuilder()
            while (true) {
                if (pos >= text.length) fail("The string has no closing quote.", pointer)
                val c = text[pos]
                when {
                    c == '"' -> {
                        pos++
                        return out.toString()
                    }

                    c == '\\' -> appendEscape(out, pointer)

                    c < ' ' -> fail("A control character in a string must be escaped.", pointer)

                    Character.isHighSurrogate(c) -> {
                        val low = text.getOrNull(pos + 1)
                        if (low == null || !Character.isLowSurrogate(low)) {
                            fail("A string contains a lone surrogate.", pointer, JsonErrorKind.ENCODING)
                        }
                        out.append(c).append(low)
                        pos += 2
                    }

                    Character.isLowSurrogate(c) ->
                        fail("A string contains a lone surrogate.", pointer, JsonErrorKind.ENCODING)

                    else -> {
                        out.append(c)
                        pos++
                    }
                }
                if (out.length > limits.maxStringChars) {
                    fail("A string is longer than ${limits.maxStringChars} characters.", pointer, JsonErrorKind.LIMIT)
                }
            }
        }

        /** Appends one escape. On entry [pos] is on the backslash, on return after the escape. */
        private fun appendEscape(out: StringBuilder, pointer: String) {
            pos++ // backslash
            if (pos >= text.length) fail("The escape sequence ends too early.", pointer)
            when (val e = text[pos]) {
                '"' -> out.append('"')

                '\\' -> out.append('\\')

                '/' -> out.append('/')

                'b' -> out.append('\b')

                'f' -> out.append('\u000C')

                'n' -> out.append('\n')

                'r' -> out.append('\r')

                't' -> out.append('\t')

                'u' -> {
                    val unit = readHex4(pointer)
                    when {
                        Character.isHighSurrogate(unit) -> {
                            if (!text.startsWith("\\u", pos + 1)) {
                                fail("A string contains a lone surrogate.", pointer, JsonErrorKind.ENCODING)
                            }
                            pos += 2
                            val low = readHex4(pointer)
                            if (!Character.isLowSurrogate(low)) {
                                fail("A string contains a lone surrogate.", pointer, JsonErrorKind.ENCODING)
                            }
                            out.append(unit).append(low)
                        }

                        Character.isLowSurrogate(unit) ->
                            fail("A string contains a lone surrogate.", pointer, JsonErrorKind.ENCODING)

                        else -> out.append(unit)
                    }
                }

                else -> fail("Unknown escape sequence '\\${printable(e)}'.", pointer)
            }
            pos++
        }

        /** Reads the 4 hex digits after `u` at [pos]. On return [pos] is on the last digit. */
        private fun readHex4(pointer: String): Char {
            if (pos + HEX_DIGITS >= text.length) fail("A \\u escape needs four hexadecimal digits.", pointer)
            var value = 0
            for (i in 1..HEX_DIGITS) {
                val digit = Character.digit(text[pos + i], HEX_RADIX)
                if (digit < 0) fail("A \\u escape needs four hexadecimal digits.", pointer)
                value = value * HEX_RADIX + digit
            }
            pos += HEX_DIGITS
            return value.toChar()
        }

        private fun parseNumber(pointer: String): JsonNumber {
            val start = pos
            if (peek() == '-') pos++
            when {
                peek() == '0' -> {
                    pos++
                    if (peek()?.isAsciiDigit() == true) fail("A number must not have a leading zero.", pointer)
                }

                peek()?.isAsciiDigit() == true -> skipDigits()

                else -> fail("A digit must follow the minus sign.", pointer)
            }
            if (peek() == '.') {
                pos++
                if (peek()?.isAsciiDigit() != true) fail("A digit must follow the decimal point.", pointer)
                skipDigits()
            }
            if (peek() == 'e' || peek() == 'E') {
                pos++
                if (peek() == '+' || peek() == '-') pos++
                val exponentStart = pos
                if (peek()?.isAsciiDigit() != true) fail("A digit must follow the exponent sign.", pointer)
                skipDigits()
                if (pos - exponentStart > JsonLimits.MAX_EXPONENT_DIGITS) {
                    fail(
                        "An exponent has more than ${JsonLimits.MAX_EXPONENT_DIGITS} digits.",
                        pointer,
                        JsonErrorKind.LIMIT,
                    )
                }
            }
            if (pos - start > limits.maxNumberChars) {
                pos = start
                fail("A number is longer than ${limits.maxNumberChars} characters.", pointer, JsonErrorKind.LIMIT)
            }
            return JsonNumber(text.substring(start, pos))
        }

        private fun parseLiteral(word: String, value: JsonValue, pointer: String): JsonValue {
            if (!text.startsWith(word, pos)) fail("Unexpected word. Use true, false or null.", pointer)
            pos += word.length
            return value
        }

        private fun skipDigits() {
            while (peek()?.isAsciiDigit() == true) pos++
        }

        private fun skipWhitespace() {
            while (pos < text.length) {
                when (text[pos]) {
                    ' ', '\t', '\n', '\r' -> pos++
                    else -> return
                }
            }
        }

        private fun peek(): Char? = text.getOrNull(pos)

        private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

        private fun printable(c: Char): String =
            if (c >= ' ' && c.code <= ASCII_MAX) c.toString() else "U+%04X".format(c.code)

        private fun printableKey(key: String): String =
            key.take(MAX_KEY_IN_MESSAGE).map { if (it < ' ' || it.code > ASCII_MAX) '?' else it }.joinToString("")

        private fun fail(reason: String, pointer: String, kind: JsonErrorKind = JsonErrorKind.SYNTAX): Nothing {
            var line = 1
            var column = 1
            val end = minOf(pos, text.length)
            for (i in 0 until end) {
                if (text[i] == '\n') {
                    line++
                    column = 1
                } else {
                    column++
                }
            }
            throw JsonParseException(kind, reason, line, column, pointer)
        }
    }

    private companion object {
        private const val BYTE_ORDER_MARK = "\uFEFF"
        private const val HEX_DIGITS = 4
        private const val HEX_RADIX = 16
        private const val ASCII_MAX = 126
        private const val MAX_KEY_IN_MESSAGE = 64
    }
}

/** JSON Pointer (RFC 6901) helpers. The root pointer is the empty string. */
public object JsonPointer {
    /** Returns [parent] extended by one object key, with `~` and `/` escaped. */
    public fun child(parent: String, token: String): String = "$parent/" + token.replace("~", "~0").replace("/", "~1")

    /** Returns [parent] extended by one array index. */
    public fun child(parent: String, index: Int): String = "$parent/$index"
}
