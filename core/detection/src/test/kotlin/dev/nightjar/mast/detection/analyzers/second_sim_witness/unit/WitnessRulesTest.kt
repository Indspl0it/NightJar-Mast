package dev.nightjar.mast.detection.analyzers.second_sim_witness.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.detection.analyzers.second_sim_witness.WitnessMatch
import dev.nightjar.mast.detection.analyzers.second_sim_witness.WitnessRules
import dev.nightjar.mast.detection.analyzers.second_sim_witness.WitnessRulesResult
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.moduleFile
import org.junit.Test

/** The witness config reader and the conformance of the bundled config with the detectors. */
class WitnessRulesTest {
    private val bundled = moduleFile("src/main/assets/${WitnessRules.ASSET}").readText()

    private fun parseOk(text: String): WitnessRules = (WitnessRules.parse(text) as WitnessRulesResult.Ok).rules

    private fun assertError(text: String) {
        assertWithMessage(text).that(WitnessRules.parse(text)).isInstanceOf(WitnessRulesResult.Error::class.java)
    }

    @Test
    fun everyRuleSignalIsASignalKeyThatADetectorEmits() {
        val keys = moduleFile("src/main/assets/analyzers").listFiles().orEmpty()
            .filter { it.name.endsWith(".yaml") }
            .flatMap { file -> AnalyzerDescriptorYaml.decode(file.readText()).signals.map { it.key } }
            .toSet()

        for (rule in parseOk(bundled).rules) {
            for (signal in rule.signals) assertWithMessage("${rule.id}: $signal").that(keys).contains(signal)
        }
    }

    @Test
    fun everyResultStringExists() {
        val strings = parseOk(bundled).strings
        val names = BundledAnalyzers.stringNames("second_sim_witness")

        assertThat(names).containsAtLeast(strings.same, strings.different, strings.unknownSameNetwork, strings.notAvailable)
    }

    @Test
    fun theBundledRulesMatchTheStory() {
        val rules = parseOk(bundled)

        assertThat(rules.ruleFor("dereg_good_radio")?.match).isEqualTo(WitnessMatch.NET_TYPE_CHANGE_OR_SERVICE_LOSS)
        assertThat(rules.ruleFor("sib_flip_flop")?.match).isEqualTo(WitnessMatch.SAME_CHANGE_OWN_CELL)
        assertThat(rules.ruleFor("imei_requested_pre_security")?.lowers).isFalse()
        assertThat(rules.ruleFor("smc_without_aka")?.lowers).isFalse()
        assertThat(rules.maxWindowNs).isEqualTo(600_000_000_000L)
    }

    @Test
    fun aMinimalConfigParses() {
        val rules = parseOk(config())

        assertThat(rules.rules.single().signals).containsExactly("a_signal", "b_signal")
        assertThat(rules.rules.single().windowNs).isEqualTo(3_600_000_000_000L)
    }

    @Test
    fun badConfigsAreErrorsAndNeverThrow() {
        assertError(config().replace("kind: witness_config", "kind: gate_config"))
        assertError(config().replace("window: 1h", "window: 2h"))
        assertError(config().replace("window: 1h", "window: 0s"))
        assertError(config().replace("window: 1h", "window: soon"))
        assertError(config().replace("lowers: true", "lowers: yes"))
        assertError(config().replace("match: same_behaviour", "match: anything"))
        assertError(config().replace("[a_signal, b_signal]", "[a_signal, a_signal]"))
        assertError(config().replace("[a_signal, b_signal]", "a_signal"))
        assertError(config().replace("independence: different_home_network", "independence: none"))
        assertError(config().replace("max_lowering_steps: 1", "max_lowering_steps: 2"))
        assertError(config().replace("unlisted_signal: record_only", "unlisted_signal: lower"))
        assertError(config().replace("  same: \"@string/w_same\"\n", ""))
        assertError(config().replace("\"@string/w_same\"", "\"w_same\""))
        assertError(config() + "extra_key: 1\n")
        assertError(config() + "  stray: 1\n")
        assertError(config().replace("    lowers: true", "\tlowers: true"))
        assertError(config() + "  - id: second\n    signals: [b_signal]\n    match: same_behaviour\n    window: 1s\n    lowers: true\n")
        assertError(config().replace("    lowers: true\n", ""))
        assertError(config().substringBefore("rules:") + "rules:\nstrings:\n")
        assertError("not: [valid")
        assertError("")
        assertError("x".repeat(WitnessRules.MAX_CHARS + 1))
    }

    @Test
    fun aSignalInTwoRulesIsAnError() {
        val text = config().replace(
            "strings:",
            "  - id: second\n    signals: [b_signal]\n    match: same_behaviour\n    window: 1s\n    lowers: false\nstrings:",
        )

        assertError(text)
    }

    private fun config(): String = """
        |# A comment line.
        |id: test_witness
        |kind: witness_config
        |version: 1
        |independence: different_home_network
        |max_lowering_steps: 1
        |unlisted_signal: record_only
        |rules:
        |  - id: only_rule
        |    signals: [a_signal, b_signal]
        |    match: same_behaviour
        |    window: 1h
        |    lowers: true
        |strings:
        |  same: "@string/w_same"
        |  different: "@string/w_different"
        |  unknown_same_network: "@string/w_same_network"
        |  not_available: "@string/w_not_available"
        |
    """.trimMargin()
}
