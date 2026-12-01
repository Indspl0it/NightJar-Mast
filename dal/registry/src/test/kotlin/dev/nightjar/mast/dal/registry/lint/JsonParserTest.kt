package dev.nightjar.mast.dal.registry.lint

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

class JsonParserTest {

    private val parser = JsonParser()

    private fun parseError(text: String, p: JsonParser = parser): JsonParseException =
        assertThrows(JsonParseException::class.java) { p.parse(text) }

    private fun parseError(bytes: ByteArray, p: JsonParser = parser): JsonParseException =
        assertThrows(JsonParseException::class.java) { p.parse(bytes) }

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    // ---------------------------------------------------------------------------------------------
    // Values

    @Test
    fun parsesEveryValueType() {
        val value = parser.parse("""{"s":"a","n":-12,"f":1.5e3,"t":true,"x":false,"z":null,"a":[1,{}],"o":{}}""")

        assertThat(value).isEqualTo(
            JsonObject(
                linkedMapOf(
                    "s" to JsonString("a"),
                    "n" to JsonNumber("-12"),
                    "f" to JsonNumber("1.5e3"),
                    "t" to JsonBoolean(true),
                    "x" to JsonBoolean(false),
                    "z" to JsonNull,
                    "a" to JsonArray(listOf(JsonNumber("1"), JsonObject(emptyMap()))),
                    "o" to JsonObject(emptyMap()),
                ),
            ),
        )
    }

    @Test
    fun bytesAndTextGiveTheSameResult() {
        val text = """{"k":["\u00e9",2]}"""

        assertThat(parser.parse(text.encodeToByteArray())).isEqualTo(parser.parse(text))
    }

    @Test
    fun numberAsLongAcceptsWholeNumbersInAnyNotation() {
        assertThat(JsonNumber("42").asLong).isEqualTo(42L)
        assertThat(JsonNumber("-0").asLong).isEqualTo(0L)
        assertThat(JsonNumber("1.0").asLong).isEqualTo(1L)
        assertThat(JsonNumber("1e3").asLong).isEqualTo(1000L)
        assertThat(JsonNumber("1E2").asLong).isEqualTo(100L)
        assertThat(JsonNumber("1.5").asLong).isNull()
        assertThat(JsonNumber("1e-1").asLong).isNull()
        assertThat(JsonNumber("9223372036854775807").asLong).isEqualTo(Long.MAX_VALUE)
        assertThat(JsonNumber("9223372036854775808").asLong).isNull()
        assertThat(JsonNumber("-9223372036854775809").asLong).isNull()
    }

    @Test
    fun decodesEscapes() {
        val value = parser.parse("\"q\\\"b\\\\s\\/n\\nt\\tu\\u00e9\"")

        assertThat(value).isEqualTo(JsonString("q\"b\\s/n\nt\tu\u00e9"))
    }

    // ---------------------------------------------------------------------------------------------
    // Duplicate keys

    @Test
    fun duplicateKeyIsAnErrorWithItsPointer() {
        val top = parseError("""{"a":1,"b":2,"a":3}""")
        assertThat(top.kind).isEqualTo(JsonErrorKind.DUPLICATE_KEY)
        assertThat(top.pointer).isEqualTo("/a")

        val nested = parseError("""{"o":[{"x":1,"x":1}]}""")
        assertThat(nested.kind).isEqualTo(JsonErrorKind.DUPLICATE_KEY)
        assertThat(nested.pointer).isEqualTo("/o/0/x")
    }

    @Test
    fun keysThatDifferOnlyInEscapesAreDuplicates() {
        assertThat(parseError("""{"a":1,"\u0061":2}""").kind).isEqualTo(JsonErrorKind.DUPLICATE_KEY)
    }

    // ---------------------------------------------------------------------------------------------
    // Encoding

    @Test
    fun invalidUtf8IsRefused() {
        val cases = listOf(
            bytes('"'.code, 0xC3, '"'.code), // truncated two-byte sequence
            bytes('"'.code, 0xC0, 0xAF, '"'.code), // overlong encoding
            bytes('"'.code, 0xED, 0xA0, 0x80, '"'.code), // encoded lone surrogate
            bytes('"'.code, 0xFF, '"'.code), // byte that never occurs in UTF-8
        )
        for (input in cases) {
            assertThat(parseError(input).kind).isEqualTo(JsonErrorKind.ENCODING)
        }
    }

    @Test
    fun byteOrderMarkIsRefused() {
        assertThat(parseError(bytes(0xEF, 0xBB, 0xBF, '{'.code, '}'.code)).kind).isEqualTo(JsonErrorKind.ENCODING)
        assertThat(parseError("\uFEFF{}").kind).isEqualTo(JsonErrorKind.ENCODING)
    }

    @Test
    fun loneSurrogatesAreRefused() {
        val cases = listOf(
            "\"\\uD800\"",
            "\"\\uDC00\"",
            "\"\\uD800\\u0041\"",
            "\"\\uD800x\"",
            "\"\uD800\"",
            "\"\uDC00\"",
        )
        for (text in cases) {
            assertThat(parseError(text).kind).isEqualTo(JsonErrorKind.ENCODING)
        }
    }

    @Test
    fun surrogatePairsAreAccepted() {
        assertThat(parser.parse("\"\\uD83D\\uDE00\"")).isEqualTo(JsonString("\uD83D\uDE00"))
        assertThat(parser.parse("\"\uD83D\uDE00\"")).isEqualTo(JsonString("\uD83D\uDE00"))
        assertThat(parser.parse("\"\uD83D\uDE00\"".encodeToByteArray())).isEqualTo(JsonString("\uD83D\uDE00"))
    }

    // ---------------------------------------------------------------------------------------------
    // Limits

    @Test
    fun defaultLimitsMatchTheProfileLoader() {
        val limits = JsonLimits()

        assertThat(limits.maxBytes).isEqualTo(256 * 1024)
        assertThat(limits.maxDepth).isEqualTo(32)
        assertThat(limits.maxStringChars).isEqualTo(4096)
        assertThat(limits.maxValues).isEqualTo(65_536)
        assertThat(limits.maxNumberChars).isEqualTo(40)
        assertThat(JsonLimits.MAX_EXPONENT_DIGITS).isEqualTo(3)
    }

    @Test
    fun limitsBelowOneAreRefused() {
        assertThrows(IllegalArgumentException::class.java) { JsonLimits(maxBytes = 0) }
        assertThrows(IllegalArgumentException::class.java) { JsonLimits(maxDepth = 0) }
        assertThrows(IllegalArgumentException::class.java) { JsonLimits(maxStringChars = 0) }
        assertThrows(IllegalArgumentException::class.java) { JsonLimits(maxValues = 0) }
        assertThrows(IllegalArgumentException::class.java) { JsonLimits(maxNumberChars = 0) }
    }

    @Test
    fun fileOfExactly256KiBIsAcceptedAndOneByteMoreIsRefused() {
        val max = 256 * 1024
        val atLimit = "[" + " ".repeat(max - 2) + "]"
        val overLimit = "[" + " ".repeat(max - 1) + "]"

        assertThat(parser.parse(atLimit.encodeToByteArray())).isEqualTo(JsonArray(emptyList()))
        assertThat(parser.parse(atLimit)).isEqualTo(JsonArray(emptyList()))
        assertThat(parseError(overLimit.encodeToByteArray()).kind).isEqualTo(JsonErrorKind.LIMIT)
        assertThat(parseError(overLimit).kind).isEqualTo(JsonErrorKind.LIMIT)
    }

    @Test
    fun textLimitCountsUtf8BytesNotChars() {
        val small = JsonParser(JsonLimits(maxBytes = 4))

        assertThat(small.parse("\"\u00e9\"")).isEqualTo(JsonString("\u00e9")) // 4 bytes
        assertThat(parseError("\"\u00e9\u00e9\"", small).kind).isEqualTo(JsonErrorKind.LIMIT) // 6 bytes, 4 chars
    }

    @Test
    fun nestingOf32IsAcceptedAnd33IsRefused() {
        assertThat(parser.parse("[".repeat(32) + "]".repeat(32))).isNotNull()
        assertThat(parser.parse("{\"a\":".repeat(32) + "1" + "}".repeat(32))).isNotNull()

        val arrays = parseError("[".repeat(33) + "]".repeat(33))
        assertThat(arrays.kind).isEqualTo(JsonErrorKind.LIMIT)
        assertThat(arrays.reason).contains("deeper than 32")
        assertThat(parseError("{\"a\":".repeat(33) + "1" + "}".repeat(33)).kind).isEqualTo(JsonErrorKind.LIMIT)
    }

    @Test
    fun deepHostileNestingStopsBeforeTheStackRunsOut() {
        assertThat(parseError("[".repeat(100_000)).kind).isEqualTo(JsonErrorKind.LIMIT)
    }

    @Test
    fun stringOf4096CharsIsAcceptedAnd4097IsRefused() {
        assertThat(parser.parse("\"" + "a".repeat(4096) + "\"")).isEqualTo(JsonString("a".repeat(4096)))
        assertThat(parseError("\"" + "a".repeat(4097) + "\"").kind).isEqualTo(JsonErrorKind.LIMIT)
        // The limit applies after escapes are decoded, and to keys too.
        assertThat(parser.parse("\"" + "\\u0061".repeat(4096) + "\"")).isEqualTo(JsonString("a".repeat(4096)))
        assertThat(parseError("{\"" + "k".repeat(4097) + "\":1}").kind).isEqualTo(JsonErrorKind.LIMIT)
    }

    @Test
    fun numberOf40CharsIsAcceptedAnd41IsRefused() {
        val forty = "1" + "0".repeat(39)

        assertThat(parser.parse(forty)).isEqualTo(JsonNumber(forty))
        assertThat(parseError(forty + "0").kind).isEqualTo(JsonErrorKind.LIMIT)
    }

    @Test
    fun exponentOfThreeDigitsIsAcceptedAndFourIsRefused() {
        assertThat(parser.parse("1e999")).isEqualTo(JsonNumber("1e999"))
        assertThat(parser.parse("1E-999")).isEqualTo(JsonNumber("1E-999"))
        assertThat(parseError("1e1000").kind).isEqualTo(JsonErrorKind.LIMIT)
    }

    @Test
    fun valueCountLimitIsEnforced() {
        val small = JsonParser(JsonLimits(maxValues = 3))
        assertThat(small.parse("[1,2]")).isNotNull()
        assertThat(parseError("[1,2,3]", small).kind).isEqualTo(JsonErrorKind.LIMIT)

        // The default: 65536 values (one array and 65535 numbers) pass, one more fails.
        val atLimit = "[" + List(65_535) { "0" }.joinToString(",") + "]"
        val overLimit = "[" + List(65_536) { "0" }.joinToString(",") + "]"
        assertThat((parser.parse(atLimit) as JsonArray).items).hasSize(65_535)
        assertThat(parseError(overLimit).kind).isEqualTo(JsonErrorKind.LIMIT)
    }

    // ---------------------------------------------------------------------------------------------
    // Syntax

    @Test
    fun rejectsEmptyInput() {
        assertThat(parseError("").reason).contains("no JSON value")
        assertThat(parseError("  \n ").reason).contains("no JSON value")
        assertThat(parseError(ByteArray(0)).kind).isEqualTo(JsonErrorKind.SYNTAX)
    }

    @Test
    fun rejectsTrailingCommasCommentsAndSingleQuotes() {
        for (text in listOf("""{"a":1,}""", "[1,]", """{"a":1} // note""", "{'a':1}", "/* x */ {}")) {
            assertThat(parseError(text).kind).isEqualTo(JsonErrorKind.SYNTAX)
        }
    }

    @Test
    fun rejectsBadNumbers() {
        for (text in listOf("01", "-", "1.", "1e", "-01", "+1", "NaN", "Infinity", ".5")) {
            assertThat(parseError(text).kind).isEqualTo(JsonErrorKind.SYNTAX)
        }
    }

    @Test
    fun rejectsBadStrings() {
        for (text in listOf("\"abc", "\"a\u0001b\"", "\"\\x\"", "\"\\u12g4\"", "\"\\u12\"", "\"\\")) {
            assertThat(parseError(text).kind).isEqualTo(JsonErrorKind.SYNTAX)
        }
    }

    @Test
    fun rejectsTextAfterTheValue() {
        assertThat(parseError("{} {}").reason).contains("after the JSON value")
    }

    @Test
    fun rejectsUnclosedContainers() {
        for (text in listOf("{\"a\":1", "[1", "{\"a\"", "{\"a\":}", "{")) {
            assertThat(parseError(text).kind).isEqualTo(JsonErrorKind.SYNTAX)
        }
    }

    @Test
    fun reportsLineColumnAndPointer() {
        val error = parseError("{\n  \"a\": [1, tru]\n}")

        assertThat(error.line).isEqualTo(2)
        assertThat(error.column).isEqualTo(12)
        assertThat(error.pointer).isEqualTo("/a/1")
    }

    @Test
    fun pointerEscapesTildeAndSlash() {
        assertThat(JsonPointer.child("", "a/b~c")).isEqualTo("/a~1b~0c")
        assertThat(JsonPointer.child("/x", 3)).isEqualTo("/x/3")
        assertThat(parseError("""{"a/b":[}""").pointer).isEqualTo("/a~1b/0")
    }
}
