package dev.nightjar.mast.correlation.rules

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.SignalMapping
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.correlation.signal.ALL_DESCRIPTORS
import dev.nightjar.mast.correlation.signal.Exclusion
import dev.nightjar.mast.correlation.signal.MappingSource
import dev.nightjar.mast.correlation.signal.PhenomenonMerger
import dev.nightjar.mast.correlation.signal.SECOND_NS
import dev.nightjar.mast.correlation.signal.Signal
import dev.nightjar.mast.correlation.signal.SignalClassifier
import dev.nightjar.mast.correlation.signal.SignalSummary
import dev.nightjar.mast.correlation.signal.byIdLookup
import dev.nightjar.mast.correlation.signal.descriptor
import dev.nightjar.mast.correlation.signal.fakeBs
import dev.nightjar.mast.correlation.signal.finding
import dev.nightjar.mast.correlation.signal.redirect
import org.junit.Test

/** A rule file works from data alone: it raises a class, sets a type and adds strong weight. */
class CorrelationRuleTest {

    private val exampleCheck = descriptor(
        id = "example_check",
        signals = listOf(
            SignalMapping(key = "verdict_fail", raw = RawSeverity.INFO, incidentType = IncidentType.UNTRUSTED_TOWER),
        ),
    )
    private val classifier = SignalClassifier(byIdLookup(ALL_DESCRIPTORS + exampleCheck))

    private fun signals(vararg findings: Finding): List<Signal> =
        PhenomenonMerger().merge(findings.map(classifier::classify))

    private fun exampleFinding(analyzerId: String = "example_check", atNs: Long = 0L): Finding = finding(
        analyzerId = analyzerId,
        reason = "verdict_fail",
        severity = RawSeverity.INFO,
        phenomenon = "cell.example_check",
        atNs = atNs,
        evidence = listOf(9L),
        incidentType = IncidentType.UNTRUSTED_TOWER,
    )

    private fun testRules(): RuleSet {
        val name = "example-double-weight.yaml"
        val text = """
            id: example_double_weight
            match:
              phenomenon: cell.example_check
            raise_class: strong
            incident_type: untrusted_tower
            strong_weight: 2
        """.trimIndent()
        val result = CorrelationRuleLoader.load(listOf(RuleFile(name, text)))
        assertThat(result.errors).isEmpty()
        return result.rules
    }

    @Test
    fun `a rule file loads with its documented effect`() {
        val rule = testRules().rules.single()
        assertThat(rule.id).isEqualTo("example_double_weight")
        assertThat(rule.match).isEqualTo(RuleMatch(phenomenon = "cell.example_check"))
        assertThat(rule.raiseTo).isEqualTo(SignalClass.STRONG)
        assertThat(rule.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(rule.strongWeight).isEqualTo(2)
    }

    @Test
    fun `one matching signal counts as two strong signals once the rule loads`() {
        val before = signals(exampleFinding())
        assertThat(before.single().signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(SignalSummary.of(before)).isEqualTo(SignalSummary(0, 0, 1, 0, 0))

        val rules = testRules()
        val after = rules.apply(before).single()
        assertThat(after.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(after.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(after.decidingStep.source).isEqualTo(MappingSource.RULE)
        assertThat(after.mappingPath.last().line).isEqualTo("rule strong example_double_weight")
        assertThat(rules.summaryOf(before)).isEqualTo(SignalSummary(2, 0, 0, 0, 0))
    }

    @Test
    fun `the rule adds to independent evidence and leaves other signals alone`() {
        val input = signals(exampleFinding(), fakeBs(atNs = 10 * SECOND_NS))
        val rules = testRules()
        val after = rules.apply(input)
        assertThat(after[1]).isEqualTo(input[1])
        assertThat(rules.summaryOf(input)).isEqualTo(SignalSummary(3, 0, 0, 0, 0))
    }

    @Test
    fun `a rule never lowers a class`() {
        val rule = CorrelationRule(
            id = "lower_attempt",
            file = "lower.yaml",
            match = RuleMatch(analyzerId = "redirect_downgrade"),
            raiseTo = SignalClass.WEAK,
        )
        val input = signals(redirect())
        val after = RuleSet(listOf(rule)).apply(input)
        assertThat(after).isEqualTo(input)
        assertThat(after.single().signalClass).isEqualTo(SignalClass.STRONG)
    }

    @Test
    fun `a signal that does not count is never raised or weighted`() {
        val input = signals(exampleFinding(analyzerId = "unknown_analyzer"))
        assertThat(input.single().exclusion).isEqualTo(Exclusion.UNKNOWN_ANALYZER)
        val rules = testRules()
        assertThat(rules.apply(input)).isEqualTo(input)
        assertThat(rules.strongWeightOf(input.single())).isEqualTo(1)
        assertThat(rules.summaryOf(input)).isEqualTo(SignalSummary(0, 0, 0, 0, 1))
    }

    @Test
    fun `analyzer and reason must hold for the same member`() {
        val signal = signals(redirect()).single()
        val both = RuleMatch(analyzerId = "redirect_downgrade", reason = "redirect_before_security")
        assertThat(both.matches(signal)).isTrue()
        assertThat(RuleMatch(analyzerId = "redirect_downgrade", reason = "fake_bs").matches(signal)).isFalse()
        assertThat(RuleMatch(phenomenon = "cell.other").matches(signal)).isFalse()
    }

    @Test
    fun `an empty rule set changes nothing`() {
        val input = signals(redirect(), exampleFinding(atNs = SECOND_NS))
        val empty = RuleSet(emptyList())
        assertThat(empty.apply(input)).isEqualTo(input)
        assertThat(empty.summaryOf(input)).isEqualTo(SignalSummary.of(input))
    }
}
