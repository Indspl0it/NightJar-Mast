package dev.nightjar.mast.store.export.chain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class JcsTest {
    @Test
    fun objectKeysAreSortedAndHaveNoWhiteSpace() {
        val value = JsonObject("b" to JsonInt(2), "a" to JsonString("x"), "c" to JsonArray(listOf(JsonInt(1), JsonNull)))
        assertEquals("""{"a":"x","b":2,"c":[1,null]}""", Jcs.serialize(value))
    }

    @Test
    fun keysSortByUtf16CodeUnitsNotCodePoints() {
        // U+FF5E is one code unit 0xFF5E. U+1F600 is the pair 0xD83D 0xDE00, which sorts before it.
        val value = JsonObject("\uFF5E" to JsonInt(1), "\uD83D\uDE00" to JsonInt(2))
        assertEquals("{\"\uD83D\uDE00\":2,\"\uFF5E\":1}", Jcs.serialize(value))
    }

    @Test
    fun stringsUseShortEscapesAndLowerCaseUnicodeEscapes() {
        val text = "q\" b\\ \b\t\n\u000C\r \u0001\u001f \u007f é"
        assertEquals(
            "\"q\\\" b\\\\ \\b\\t\\n\\f\\r \\u0001\\u001f \u007f é\"",
            Jcs.serialize(JsonString(text)),
        )
    }

    @Test
    fun nonBmpCharactersStayLiteral() {
        assertEquals("\"\uD83D\uDE00\"", Jcs.serialize(JsonString("\uD83D\uDE00")))
    }

    @Test
    fun loneSurrogateIsRejected() {
        assertFailsWith<IllegalArgumentException> { Jcs.serialize(JsonString("a\uD83D")) }
        assertFailsWith<IllegalArgumentException> { Jcs.serialize(JsonString("\uDE00a")) }
    }

    @Test
    fun integersAndLiteralsSerialize() {
        assertEquals("0", Jcs.serialize(JsonInt(0)))
        assertEquals("-17", Jcs.serialize(JsonInt(-17)))
        assertEquals("9007199254740991", Jcs.serialize(JsonInt(MAX_SAFE_INTEGER)))
        assertEquals("true", Jcs.serialize(JsonBool(true)))
        assertEquals("false", Jcs.serialize(JsonBool(false)))
    }

    @Test
    fun integerBeyondTheExactRangeIsRejected() {
        assertFailsWith<IllegalArgumentException> { JsonInt(MAX_SAFE_INTEGER + 1) }
    }

    @Test
    fun numbersWithAFractionOrExponentAreRejected() {
        for (text in listOf("0.5", "3.0", "1e3", "1E3", "-1.25", "2e-7", "[1.5]", "{\"a\":0.25}")) {
            assertFailsWith<JsonParseException>("accepted: $text") { JsonParser.parse(text) }
        }
    }

    @Test
    fun emptyContainersSerialize() {
        assertEquals("{}", Jcs.serialize(JsonObject(emptyMap())))
        assertEquals("[]", Jcs.serialize(JsonArray(emptyList())))
    }

    @Test
    fun parserAndWriterRoundTripToTheSameText() {
        // The chain accepts integers only, so the sample holds no fraction.
        val canonical = """{"a":[1,-25,{"k":"v\n"}],"b":null,"c":true,"d":"é"}"""
        assertEquals(canonical, Jcs.serialize(JsonParser.parse(canonical)))
    }

    @Test
    fun parserNormalizesWhiteSpaceAndKeyOrder() {
        val loose = " { \"b\" : 2 ,\n \"a\" : [ 1 , 2 ] } "
        assertEquals("""{"a":[1,2],"b":2}""", Jcs.serialize(JsonParser.parse(loose)))
    }

    @Test
    fun parserRejectsBadInput() {
        val bad = listOf(
            "", "{", "[1,]", "{\"a\":1,}", "{\"a\":1,\"a\":2}", "01", "-", ".5", "+1", "\"a", "\"\u0001\"",
            "\"\\x\"", "\"\\ud83d\"", "{} x", "nul", "9007199254740992",
        )
        for (text in bad) {
            assertFailsWith<JsonParseException>("accepted: $text") { JsonParser.parse(text) }
        }
    }

    @Test
    fun parserRejectsDeepNesting() {
        assertFailsWith<JsonParseException> { JsonParser.parse("[".repeat(40) + "]".repeat(40)) }
    }
}
