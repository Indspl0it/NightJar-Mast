package dev.nightjar.mast.hook.entry

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ScopeJsonTest {
    @Test
    fun readsObjectsArraysStringsNumbersAndWords() {
        val value = ScopeJson.parse(""" { "a": [1, "x\n\u0041\"", true, false, null, {"b": -2.5e1}], "c": {} } """)

        assertThat(value).isEqualTo(
            mapOf(
                "a" to listOf(1.0, "x\nA\"", true, false, ScopeJson.JsonNull, mapOf("b" to -25.0)),
                "c" to emptyMap<String, Any>(),
            ),
        )
    }

    @Test
    fun theLastValueOfARepeatedKeyWins() {
        assertThat(ScopeJson.parse("""{"a":1,"a":2}""")).isEqualTo(mapOf("a" to 2.0))
    }

    @Test
    fun badTextGivesNullAndNeverThrows() {
        listOf(
            "", " ", "{", "}", "[1,]", "[1 2]", "{\"a\"}", "{\"a\":}", "{a:1}", "\"open", "\"\\x\"", "\"\\u12\"",
            "tru", "nul", "-", "1.2.3", "{} {}", "[", "{\"a\":1,", "\"a\nb\"", "\u0000",
        ).forEach { assertThat(ScopeJson.parse(it)).isNull() }
    }

    @Test
    fun nestingDeeperThanTheLimitGivesNull() {
        val ok = "[".repeat(ScopeJson.MAX_DEPTH) + "]".repeat(ScopeJson.MAX_DEPTH)
        val tooDeep = "[".repeat(ScopeJson.MAX_DEPTH + 2) + "]".repeat(ScopeJson.MAX_DEPTH + 2)
        val hostile = "[".repeat(100_000)

        assertThat(ScopeJson.parse(ok)).isNotNull()
        assertThat(ScopeJson.parse(tooDeep)).isNull()
        assertThat(ScopeJson.parse(hostile)).isNull()
    }
}
