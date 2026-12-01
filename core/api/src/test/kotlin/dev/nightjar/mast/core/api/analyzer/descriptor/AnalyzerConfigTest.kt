package dev.nightjar.mast.core.api.analyzer.descriptor

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlScalar
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import org.junit.Assert.assertThrows
import org.junit.Test

class AnalyzerConfigTest {

    private val gateConfig = """
        id: context_gates
        kind: gate_config
        version: 3
        attach_window_seconds: 30
        familiar_area:
          days: 14
          min_visits: 3
    """.trimIndent()

    private fun problemsOf(yaml: String): List<AnalyzerDescriptorProblem> =
        assertThrows(AnalyzerDescriptorException::class.java) { AnalyzerConfigYaml.readHeader(yaml) }.problems

    private val schema: YamlMap = run {
        val stream = checkNotNull(AnalyzerConfigYaml::class.java.getResourceAsStream(AnalyzerConfigYaml.SCHEMA_RESOURCE))
        Yaml.default.parseToYamlNode(stream.reader(Charsets.UTF_8).use { it.readText() }) as YamlMap
    }

    // Config schema

    @Test
    fun `a config file reads its common fields and keeps the other keys open`() {
        val header = AnalyzerConfigYaml.readHeader(gateConfig)
        assertThat(header).isEqualTo(
            AnalyzerConfigHeader(
                id = "context_gates",
                kind = AnalyzerConfigKind.GATE_CONFIG,
                version = 3,
                settingKeys = listOf("attach_window_seconds", "familiar_area"),
            ),
        )
    }

    @Test
    fun `the six config kinds are accepted and others are not`() {
        assertThat(AnalyzerConfigKind.entries.map { it.yamlName }).containsExactly(
            "correlation_config",
            "baseline_config",
            "gate_config",
            "lint_config",
            "witness_config",
            "ml",
        ).inOrder()
        for (kind in AnalyzerConfigKind.entries) {
            val yaml = "kind: ${kind.yamlName}\nversion: 1"
            assertThat(AnalyzerConfigYaml.readHeader(yaml).kind).isEqualTo(kind)
        }
        assertThat(problemsOf("kind: sequence\nversion: 1").map { it.path }).containsExactly("kind")
    }

    @Test
    fun `kind and version are required and id is optional`() {
        val minimal = AnalyzerConfigYaml.readHeader("kind: ml\nversion: 1")
        assertThat(minimal.id).isNull()
        assertThat(minimal.settingKeys).isEmpty()
        assertThat(problemsOf("version: 1").map { it.path }).containsExactly("kind")
        assertThat(problemsOf("kind: ml").map { it.path }).containsExactly("version")
        assertThat(problemsOf("").map { it.path }).isNotEmpty()
    }

    @Test
    fun `bad common values are errors with their path`() {
        assertThat(problemsOf("id: det51_baselines\nkind: ml\nversion: 1").map { it.path }).containsExactly("id")
        assertThat(problemsOf("id: Gates\nkind: ml\nversion: 1").map { it.path }).containsExactly("id")
        assertThat(problemsOf("id: [a]\nkind: ml\nversion: 1").map { it.path }).containsExactly("id")
        assertThat(problemsOf("id: null\nkind: ml\nversion: 1").map { it.path }).containsExactly("id")
        assertThat(problemsOf("kind: ml\nversion: 0").map { it.path }).containsExactly("version")
        assertThat(problemsOf("kind: ml\nversion: two").map { it.path }).containsExactly("version")
        assertThat(problemsOf("kind: [ml]\nversion: 1").map { it.path }).containsExactly("kind")
    }

    @Test
    fun `kind-specific keys are open and non-map files are errors`() {
        val header = AnalyzerConfigYaml.readHeader("kind: lint_config\nversion: 2\nrules: [a, b]\nstates: x")
        assertThat(header.settingKeys).containsExactly("rules", "states").inOrder()
        assertThat(problemsOf("- kind: ml").map { it.path }).containsExactly("")
        assertThat(problemsOf("kind: [unclosed")).isNotEmpty()
    }

    @Test
    fun `a config file is not an analyzer descriptor`() {
        val e = assertThrows(AnalyzerDescriptorException::class.java) { AnalyzerDescriptorYaml.decode(gateConfig) }
        assertThat(e.problems).isNotEmpty()
    }

    @Test
    fun `the config schema matches the reader`() {
        assertThat(schema.getScalar("\$schema")?.content).isEqualTo("https://json-schema.org/draft/2020-12/schema")
        assertThat(schema.getScalar("additionalProperties")?.content).isEqualTo("true")
        val required = checkNotNull(schema.get<YamlList>("required")).items.map { (it as YamlScalar).content }
        assertThat(required).containsExactly("kind", "version").inOrder()
        val properties = checkNotNull(schema.get<YamlMap>("properties"))
        assertThat(properties.entries.keys.map { it.content }).containsExactlyElementsIn(AnalyzerConfigYaml.COMMON_FIELDS)
        val kinds = checkNotNull(properties.get<YamlMap>("kind")?.get<YamlList>("enum")).items.map { (it as YamlScalar).content }
        assertThat(kinds).containsExactlyElementsIn(AnalyzerConfigKind.entries.map { it.yamlName }).inOrder()
        val pluginId = checkNotNull(schema.get<YamlMap>("\$defs")?.get<YamlMap>("pluginId"))
        assertThat(pluginId.getScalar("pattern")?.content).isEqualTo(FeatureDescriptor.ID_PATTERN.pattern)
    }

    // Discovery paths

    @Test
    fun `analyzers are found only directly in the analyzers folder`() {
        assertThat(AnalyzerAssetPaths.ANALYZER_GLOB).isEqualTo("analyzers/*.yaml")
        assertThat(AnalyzerAssetPaths.isAnalyzerDescriptor("analyzers/identity-request.yaml")).isTrue()
        assertThat(AnalyzerAssetPaths.isAnalyzerDescriptor("analyzer-config/context-gates.yaml")).isFalse()
        assertThat(AnalyzerAssetPaths.isAnalyzerDescriptor("analyzers/sub/identity-request.yaml")).isFalse()
        assertThat(AnalyzerAssetPaths.isAnalyzerDescriptor("analyzers/identity_request.yaml")).isFalse()
        assertThat(AnalyzerAssetPaths.isAnalyzerDescriptor("analyzers/identity-request.yml")).isFalse()
        assertThat(AnalyzerAssetPaths.isAnalyzerDescriptor("analyzers/../features/x.yaml")).isFalse()
        assertThat(AnalyzerAssetPaths.isAnalyzerDescriptor("/analyzers/x.yaml")).isFalse()
        assertThat(AnalyzerAssetPaths.isAnalyzerDescriptor("analyzers/.yaml")).isFalse()
        assertThat(AnalyzerAssetPaths.isAnalyzerDescriptor("")).isFalse()
    }

    @Test
    fun `config files are found only in the config folder`() {
        assertThat(AnalyzerAssetPaths.CONFIG_DIR).isEqualTo("analyzer-config")
        assertThat(AnalyzerAssetPaths.isAnalyzerConfig("analyzer-config/context-gates.yaml")).isTrue()
        assertThat(AnalyzerAssetPaths.isAnalyzerConfig("analyzers/identity-request.yaml")).isFalse()
    }

    @Test
    fun `the file name comes from the id and never holds a requirement number`() {
        assertThat(AnalyzerAssetPaths.fileNameFor("identity_request")).isEqualTo("identity-request.yaml")
        assertThat(AnalyzerAssetPaths.idForFileName("identity-request.yaml")).isEqualTo("identity_request")
        assertThat(AnalyzerAssetPaths.idForFileName("Identity.yaml")).isNull()
        assertThrows(IllegalArgumentException::class.java) { AnalyzerAssetPaths.fileNameFor("det04_identity") }
        assertThrows(IllegalArgumentException::class.java) { AnalyzerAssetPaths.fileNameFor("Identity") }
        assertThrows(IllegalArgumentException::class.java) { AnalyzerAssetPaths.fileNameFor("") }
    }
}
