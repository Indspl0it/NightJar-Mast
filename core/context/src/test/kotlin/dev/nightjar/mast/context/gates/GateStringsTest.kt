package dev.nightjar.mast.context.gates

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.File

class GateStringsTest {
    private val strings: Map<String, String> by lazy {
        val xml = File("src/main/res/values/strings_gates.xml").readText()
        Regex("""<string name="([a-z0-9_]+)">([^<]*)</string>""").findAll(xml)
            .associate { it.groupValues[1] to it.groupValues[2] }
    }

    @Test
    fun `every explanation key of a context gate has a string`() {
        val keys = GateKeys.CONTEXT_GATES.flatMap { listOf(GateKeys.fired(it), GateKeys.notFired(it)) } +
            GateKeys.UNKNOWN
        assertThat(strings.keys).containsAtLeastElementsIn(keys)
    }

    @Test
    fun `gate strings follow the plain language limits`() {
        for ((key, text) in strings) {
            assertThat(text).doesNotContain(";")
            for (sentence in text.split(". ").map { it.trim() }.filter { it.isNotEmpty() }) {
                val words = sentence.split(Regex("\\s+")).size
                assertWithMessage(key).that(words).isAtMost(25)
            }
        }
    }
}
