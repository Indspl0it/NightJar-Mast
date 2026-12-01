package dev.nightjar.mast.correlation.rules

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import org.junit.Test

/** A rule file that the loader cannot read gives no rule and one error. The others still load. */
class CorrelationRuleLoaderTest {

    private val valid = """
        # A comment line.
        id: paging_attach   # A comment after a value.
        match:
          phenomenon: "paging.rate_high"
          analyzer: 'paging_rate'
        incident_type: location_asked
    """.trimIndent()

    private fun load(vararg files: Pair<String, String>): RuleLoadResult =
        CorrelationRuleLoader.load(files.map { RuleFile(it.first, it.second) })

    @Test
    fun `a valid file with comments and quotes loads`() {
        val result = load("a.yaml" to valid)
        assertThat(result.errors).isEmpty()
        val rule = result.rules.rules.single()
        assertThat(rule.match).isEqualTo(RuleMatch(phenomenon = "paging.rate_high", analyzerId = "paging_rate"))
        assertThat(rule.incidentType).isEqualTo(IncidentType.LOCATION_REQUESTED)
        assertThat(rule.raiseTo).isNull()
        assertThat(rule.strongWeight).isEqualTo(1)
        assertThat(rule.file).isEqualTo("a.yaml")
    }

    @Test
    fun `broken files give errors and the valid file still loads`() {
        val broken = listOf(
            "b1.yaml" to "id: x\nmatch:\n  phenomenon: p\nraise_class: strong\ncolour: red",
            "b2.yaml" to "id: x2\nmatch:\n  phenomenon: p\nraise_class: huge",
            "b3.yaml" to "id: x3\nmatch:\n  phenomenon: p\nstrong_weight: 4",
            "b4.yaml" to "id: x4\nmatch:\n  phenomenon: p",
            "b5.yaml" to "id: x5\nraise_class: strong",
            "b6.yaml" to "id: x6\nmatch:\n  - phenomenon: p\nraise_class: strong",
            "b7.yaml" to "id: x7\nmatch:\n\tphenomenon: p\nraise_class: strong",
            "b8.yaml" to "id: x8\nmatch:\n  inner:\n    phenomenon: p\nraise_class: strong",
            "b9.yaml" to "id: x9\nmatch: p\nraise_class: strong",
            "c1.yaml" to "id: Bad-Id\nmatch:\n  phenomenon: p\nraise_class: strong",
            "c2.yaml" to "id: x10\nmatch:\n  colour: p\nraise_class: strong",
            "c3.yaml" to "id: x11\nmatch:\nraise_class: strong",
            "c4.yaml" to "id: x12\nid: x13\nmatch:\n  phenomenon: p\nraise_class: strong",
            "c5.yaml" to "id: \"x14\nmatch:\n  phenomenon: p\nraise_class: strong",
            "c6.yaml" to "",
            "c7.yaml" to "id: x15\nmatch:\n  phenomenon: p\nstrong_weight: two",
        )
        val result = load("a.yaml" to valid, *broken.toTypedArray())
        assertThat(result.rules.rules.map { it.id }).containsExactly("paging_attach")
        assertThat(result.errors.map { it.file }).containsExactlyElementsIn(broken.map { it.first }).inOrder()
    }

    @Test
    fun `a repeated rule ID is refused in the second file`() {
        val result = load("a.yaml" to valid, "z.yaml" to valid)
        assertThat(result.rules.rules).hasSize(1)
        assertThat(result.rules.rules.single().file).isEqualTo("a.yaml")
        assertThat(result.errors.single().file).isEqualTo("z.yaml")
    }

    @Test
    fun `rules are in ID order and files load in name order`() {
        val second = "id: alpha_raise\nmatch:\n  reason: r\nraise_class: medium"
        val result = load("b.yaml" to valid, "a.yaml" to second)
        assertThat(result.rules.rules.map { it.id }).containsExactly("alpha_raise", "paging_attach").inOrder()
        assertThat(result.rules.rules.first().raiseTo).isEqualTo(SignalClass.MEDIUM)
    }

    @Test
    fun `too many files or too long a file are refused`() {
        val many = (1..CorrelationRuleLoader.MAX_FILES + 2).map {
            "f%03d.yaml".format(it) to valid.replace("paging_attach", "r$it")
        }
        val result = load(*many.toTypedArray())
        assertThat(result.rules.rules).hasSize(CorrelationRuleLoader.MAX_FILES)
        assertThat(result.errors).hasSize(2)

        val long = valid + "\n#" + "x".repeat(RuleYaml.MAX_CHARS)
        assertThat(load("long.yaml" to long).errors.single().file).isEqualTo("long.yaml")
    }

    @Test
    fun `the parser reports the line of the problem`() {
        val result = RuleYaml.parse("id: a\nmatch:\n  phenomenon: p\n  phenomenon: q")
        assertThat(result).isEqualTo(RuleYaml.Result.Error(4, "The key 'phenomenon' is repeated."))
    }
}
