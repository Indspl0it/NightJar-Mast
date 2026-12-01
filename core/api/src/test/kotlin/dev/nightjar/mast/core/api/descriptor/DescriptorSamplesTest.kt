package dev.nightjar.mast.core.api.descriptor

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerAssetPaths
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigYaml
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorException
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorProblem
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerKind
import dev.nightjar.mast.core.api.feature.FeatureDescriptorException
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
import dev.nightjar.mast.core.api.feature.FeatureKind
import org.junit.Test
import kotlin.test.assertFailsWith

/**
 * Checks the sample descriptor files in `src/test/resources/descriptors`: the positive samples
 * pass, and every negative sample breaks exactly one rule and fails at the expected field.
 * All values in the files are synthetic.
 */
class DescriptorSamplesTest {

    private fun sample(path: String): String {
        val stream = checkNotNull(DescriptorSamplesTest::class.java.getResourceAsStream("/descriptors/$path")) {
            "Missing sample $path"
        }
        return stream.reader(Charsets.UTF_8).use { it.readText() }
    }

    private fun analyzerProblems(file: String): List<AnalyzerDescriptorProblem> =
        assertFailsWith<AnalyzerDescriptorException>("$file must fail") {
            AnalyzerDescriptorYaml.decode(sample("negative/$file.yaml"))
        }.problems

    private fun featureProblems(file: String): List<Pair<String, String>> =
        assertFailsWith<FeatureDescriptorException>("$file must fail") {
            FeatureDescriptorYaml.decode(sample("negative/$file.yaml"))
        }.problems.map { it.path to it.message }

    private fun configProblems(file: String): List<AnalyzerDescriptorProblem> =
        assertFailsWith<AnalyzerDescriptorException>("$file must fail") {
            AnalyzerConfigYaml.readHeader(sample("negative/$file.yaml"))
        }.problems

    /** The analyzer sample fails with exactly one problem, at [path]. */
    private fun assertAnalyzerFailsAt(file: String, path: String) {
        assertThat(analyzerProblems(file).map { it.path }).containsExactly(path)
    }

    /** The feature sample fails with exactly one problem, at [path]. */
    private fun assertFeatureFailsAt(file: String, path: String) {
        assertThat(featureProblems(file).map { it.first }).containsExactly(path)
    }

    // Positive samples.

    @Test
    fun `the identity request analyzer sample passes`() {
        val descriptor = AnalyzerDescriptorYaml.decode(sample("positive/identity-request.yaml"))

        assertThat(descriptor.problems()).isEmpty()
        assertThat(descriptor.id).isEqualTo("identity_request")
        assertThat(descriptor.version).isEqualTo(5)
        assertThat(descriptor.kind).isEqualTo(AnalyzerKind.SEQUENCE)
        assertThat(descriptor.transitions).isNotEmpty()
        assertThat(descriptor.signals.map { it.key }).contains("imei_after_security")
    }

    @Test
    fun `the identity request sample file name follows the analyzer id`() {
        assertThat(AnalyzerAssetPaths.fileNameFor("identity_request")).isEqualTo("identity-request.yaml")
    }

    @Test
    fun `the 2G block feature sample passes`() {
        val descriptor = FeatureDescriptorYaml.decode(sample("positive/block-2g.yaml"))

        assertThat(descriptor.problems()).isEmpty()
        assertThat(descriptor.id).isEqualTo("block_2g")
        assertThat(descriptor.kind).isEqualTo(FeatureKind.ENFORCEMENT)
        assertThat(descriptor.actionIds).containsExactly("block_2g")
    }

    @Test
    fun `the base samples of the negative analyzer samples pass`() {
        for (file in listOf("identity-probe", "null-cipher", "identity-exposure-rate", "cloned-cell")) {
            val descriptor = AnalyzerDescriptorYaml.decode(sample("positive/$file.yaml"))

            assertThat(descriptor.problems()).isEmpty()
        }
    }

    @Test
    fun `no sample contains a requirement number`() {
        // Built from parts so that this file holds no literal requirement number itself.
        val prefixes = listOf(
            "S" + "T", "T" + "K", "E" + "P", "D" + "ET", "E" + "NF", "S" + "AF", "E" + "MG", "L" + "OG",
            "D" + "AL", "P" + "RD", "U" + "S", "N" + "FR", "S" + "AC", "R" + "EC", "A" + "RC", "O" + "NB",
            "R" + "ES", "A" + "LR", "S" + "UI", "P" + "OL", "A" + "C",
        )
        val withPrefix = Regex("\\b(" + prefixes.joinToString("|") + ")-[0-9]")
        val decision = Regex("\\bR" + "-[0-9]{2}\\b")

        for (file in ALL_FILES) {
            val text = sample(file)

            assertThat(withPrefix.containsMatchIn(text)).isFalse()
            assertThat(decision.containsMatchIn(text)).isFalse()
        }
    }

    // Negative feature samples.

    @Test
    fun `a feature without cost fails at cost`() = assertFeatureFailsAt("feature-missing-cost", "cost")

    @Test
    fun `an enforcement feature without an action fails at action_ids`() =
        assertFeatureFailsAt("feature-enforcement-without-action", "action_ids")

    @Test
    fun `a feature id that looks like a requirement number fails at id`() =
        assertFeatureFailsAt("feature-requirement-number-id", "id")

    @Test
    fun `a feature with an unknown field fails at that field`() =
        assertFeatureFailsAt("feature-unknown-field", "colour")

    // Negative analyzer samples.

    @Test
    fun `a sequence analyzer without states fails at the states and at each transition that uses one`() {
        assertThat(analyzerProblems("analyzer-sequence-without-states").map { it.path })
            .containsExactly("states", "transitions[0].from", "transitions[0].to")
    }

    @Test
    fun `a transition from an unknown state fails at the from field`() =
        assertAnalyzerFailsAt("analyzer-unknown-state", "transitions[0].from")

    @Test
    fun `a guard that calls a function that does not exist fails at the guard`() =
        assertAnalyzerFailsAt("analyzer-guard-unknown-function", "transitions[0].if")

    @Test
    fun `a guard with more than 64 nodes fails at the guard`() =
        assertAnalyzerFailsAt("analyzer-guard-too-large", "transitions[0].if")

    @Test
    fun `a signal whose severity is not in severity_out fails at the signal`() =
        assertAnalyzerFailsAt("analyzer-signal-severity-not-listed", "signals[0].raw")

    @Test
    fun `a changelog without the current version fails at changelog`() =
        assertAnalyzerFailsAt("analyzer-changelog-lacks-current-version", "changelog")

    @Test
    fun `an analyzer with an unknown kind fails at kind`() =
        assertAnalyzerFailsAt("analyzer-unknown-kind", "kind")

    @Test
    fun `a rate analyzer with a threshold outside the probability range fails at threshold`() =
        assertAnalyzerFailsAt("analyzer-rate-threshold-out-of-range", "threshold")

    @Test
    fun `a signal class without an incident type fails at incident_type`() =
        assertAnalyzerFailsAt("analyzer-signal-class-without-incident-type", "incident_type")

    @Test
    fun `a misspelled consumes name fails at that consumes entry`() =
        assertAnalyzerFailsAt("analyzer-misspelled-consumes", "consumes[0]")

    @Test
    fun `a wait of zero seconds is not a wait`() = assertNotAWait("analyzer-after-zero-seconds")

    @Test
    fun `a wait of more than 365 days is not a wait`() = assertNotAWait("analyzer-after-over-365-days")

    @Test
    fun `a wait of zero events is not a wait`() = assertNotAWait("analyzer-after-zero-events")

    /** A bad wait fails while the file is read, so the single problem is found by its message. */
    private fun assertNotAWait(file: String) {
        val problems = analyzerProblems(file)

        assertThat(problems).hasSize(1)
        assertThat(problems.single().message).contains("is not a wait")
    }

    @Test
    fun `a transition with neither on nor after fails at that transition`() =
        assertAnalyzerFailsAt("analyzer-transition-without-on-or-after", "transitions[1]")

    @Test
    fun `a severity expression with a result that is not a severity fails at the severity`() =
        assertAnalyzerFailsAt("analyzer-severity-leaf-not-a-severity", "transitions[0].emit.severity")

    @Test
    fun `a severity expression with a result outside severity_out fails at the severity`() =
        assertAnalyzerFailsAt("analyzer-severity-leaf-not-in-severity-out", "transitions[0].emit.severity")

    @Test
    fun `a duplicate signals key fails at signals`() =
        assertAnalyzerFailsAt("analyzer-duplicate-signal-key", "signals")

    @Test
    fun `a signals key that no emit uses fails at that entry`() =
        assertAnalyzerFailsAt("analyzer-unused-signal-key", "signals[1].key")

    @Test
    fun `a tier that does not exist fails at the tiers list`() {
        val problems = analyzerProblems("analyzer-unknown-tier")

        assertThat(problems).hasSize(1)
        assertThat(problems.single().path).startsWith("tiers")
    }

    @Test
    fun `an unavailable state that does not exist fails at the unavailable list`() {
        val problems = analyzerProblems("analyzer-unknown-unavailable-state")

        assertThat(problems).hasSize(1)
        assertThat(problems.single().path).startsWith("unavailable")
    }

    @Test
    fun `a transition that emits a reason with no incident type fails at that emit`() =
        assertAnalyzerFailsAt("analyzer-transition-emit-without-incident-type", "transitions[1].emit")

    @Test
    fun `a Kotlin analyzer without signals and without the shorthand pair fails at signal_class`() =
        assertAnalyzerFailsAt("analyzer-kotlin-without-signals", "signal_class")

    // Negative config samples.

    @Test
    fun `a config file with an unknown kind fails at kind`() {
        assertThat(configProblems("config-unknown-kind").map { it.path }).containsExactly("kind")
    }

    @Test
    fun `a config file without a version fails at version`() {
        assertThat(configProblems("config-missing-version").map { it.path }).containsExactly("version")
    }

    @Test
    fun `a config file whose root is not a map fails at the root`() {
        assertThat(configProblems("config-root-not-a-map").map { it.path }).containsExactly("")
    }

    private companion object {
        val ALL_FILES: List<String> = listOf(
            "positive/identity-request.yaml",
            "positive/block-2g.yaml",
            "positive/identity-probe.yaml",
            "positive/null-cipher.yaml",
            "positive/identity-exposure-rate.yaml",
            "positive/cloned-cell.yaml",
        ) + listOf(
            "feature-missing-cost",
            "feature-enforcement-without-action",
            "feature-requirement-number-id",
            "feature-unknown-field",
            "analyzer-sequence-without-states",
            "analyzer-unknown-state",
            "analyzer-guard-unknown-function",
            "analyzer-guard-too-large",
            "analyzer-signal-severity-not-listed",
            "analyzer-changelog-lacks-current-version",
            "analyzer-unknown-kind",
            "analyzer-rate-threshold-out-of-range",
            "analyzer-signal-class-without-incident-type",
            "analyzer-misspelled-consumes",
            "analyzer-after-zero-seconds",
            "analyzer-after-over-365-days",
            "analyzer-after-zero-events",
            "analyzer-transition-without-on-or-after",
            "analyzer-severity-leaf-not-a-severity",
            "analyzer-severity-leaf-not-in-severity-out",
            "analyzer-duplicate-signal-key",
            "analyzer-unused-signal-key",
            "analyzer-unknown-tier",
            "analyzer-unknown-unavailable-state",
            "analyzer-transition-emit-without-incident-type",
            "analyzer-kotlin-without-signals",
            "config-unknown-kind",
            "config-missing-version",
            "config-root-not-a-map",
        ).map { "negative/$it.yaml" }
    }
}
