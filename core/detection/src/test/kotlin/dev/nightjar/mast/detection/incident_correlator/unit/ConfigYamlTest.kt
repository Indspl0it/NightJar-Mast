package dev.nightjar.mast.detection.incident_correlator.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigYaml
import dev.nightjar.mast.detection.analyzers.support.moduleFile
import org.junit.Assert.assertThrows
import org.junit.Test

/** Tests of the config file reader that the conformance tests use. */
class ConfigYamlTest {
    @Test
    fun `reads block maps, block lists, flow values and comments`() {
        val parsed = ConfigYaml.parse(
            """
            # A comment line.
            id: sample   # a comment after a value
            version: 2
            text: "a # in quotes, and a \"quote\""
            limits: { strong: 1, list: [a, b], inner: { x: -110 } }
            names: [one, two]
            empty: []
            nested:
              child: 3
              deeper:
                leaf: true
            rules:
              - { verdict: info }
              - verdict: likely_attack
                min: { strong: 2 }
                same_tower: true
              - plain
            """.trimIndent(),
        )

        assertThat(parsed.keys).containsExactly(
            "id", "version", "text", "limits", "names", "empty", "nested", "rules",
        ).inOrder()
        assertThat(parsed.text("id")).isEqualTo("sample")
        assertThat(parsed.int("version")).isEqualTo(2)
        assertThat(parsed.text("text")).isEqualTo("a # in quotes, and a \"quote\"")
        assertThat(parsed.map("limits").map("inner").int("x")).isEqualTo(-110)
        assertThat(parsed.map("limits").texts("list")).containsExactly("a", "b").inOrder()
        assertThat(parsed.texts("names")).containsExactly("one", "two").inOrder()
        assertThat(parsed.list("empty")).isEmpty()
        assertThat(parsed.map("nested").map("deeper").bool("leaf")).isTrue()
        val rules = parsed.list("rules")
        assertThat(rules).hasSize(3)
        @Suppress("UNCHECKED_CAST")
        val second = rules[1] as Map<String, Any>
        assertThat(second.keys).containsExactly("verdict", "min", "same_tower").inOrder()
        assertThat(rules[2]).isEqualTo("plain")
    }

    @Test
    fun `refuses what it cannot read, with the line`() {
        val bad = mapOf(
            "a: 1\na: 2" to 2,
            "a: { b: 1" to 1,
            "a: [1, 2" to 1,
            "a: \"open" to 1,
            "a: >-\n  text" to 1,
            "a: &anchor 1" to 1,
            "a:\n\tb: 1" to 2,
            "a:" to 1,
            "a: 1\n    b: 2" to 2,
            "- a\nb: 1" to 2,
            "just text" to 1,
            "a: { b: 1, b: 2 }" to 1,
            "a: \"bad \\q escape\"" to 1,
            "" to 0,
        )
        for ((text, line) in bad) {
            val error = assertThrows(ConfigYamlException::class.java) { ConfigYaml.parse(text) }
            assertWithMessage(text).that(error.line).isEqualTo(line)
        }
    }

    @Test
    fun `typed access fails on the wrong type`() {
        val parsed = ConfigYaml.parse("a: x\nb: [1]\nc: { d: 1 }")

        assertThrows(AssertionError::class.java) { parsed.int("a") }
        assertThrows(AssertionError::class.java) { parsed.bool("a") }
        assertThrows(AssertionError::class.java) { parsed.text("b") }
        assertThrows(AssertionError::class.java) { parsed.map("b") }
        assertThrows(AssertionError::class.java) { parsed.list("c") }
        assertThrows(AssertionError::class.java) { parsed.text("missing") }
        assertThrows(AssertionError::class.java) { resourceRef("plain") }
    }

    @Test
    fun `every shipped config file reads, and its header agrees with the common reader`() {
        val names = moduleFile("src/main/assets/analyzer-config").list().orEmpty()
            .filter { it.endsWith(".yaml") }.map { it.removeSuffix(".yaml") }.sorted()
        assertThat(names).containsAtLeast("incident-correlator", "baselines", "context-gates", "analyzer-versioning")

        for (name in names) {
            val text = ConfigYaml.text(name)
            val parsed = ConfigYaml.parse(text)
            val header = AnalyzerConfigYaml.readHeader(text)
            assertWithMessage(name).that(parsed.text("kind")).isEqualTo(header.kind.yamlName)
            assertWithMessage(name).that(parsed.int("version")).isEqualTo(header.version)
            assertWithMessage(name).that(parsed.keys.filter { it !in AnalyzerConfigYaml.COMMON_FIELDS })
                .containsExactlyElementsIn(header.settingKeys).inOrder()
            assertWithMessage(name).that(header.id?.replace('_', '-')).isEqualTo(name)
        }
    }
}
