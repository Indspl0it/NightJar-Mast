package dev.nightjar.mast.core.api.analyzer.descriptor

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlScalar
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import kotlinx.serialization.KSerializer
import org.junit.Test

/**
 * Checks that the JSON Schema and the Kotlin model describe the same file format.
 * JSON is valid YAML, so the YAML parser reads the schema.
 */
class AnalyzerDescriptorSchemaTest {

    private fun resource(path: String): String {
        val stream = checkNotNull(AnalyzerDescriptorYaml::class.java.getResourceAsStream(path)) { "Missing $path" }
        return stream.reader(Charsets.UTF_8).use { it.readText() }
    }

    private val schema: YamlMap = Yaml.default.parseToYamlNode(resource(AnalyzerDescriptorYaml.SCHEMA_RESOURCE)) as YamlMap
    private val properties: YamlMap = schema.map("properties")
    private val defs: YamlMap = schema.map("\$defs")

    private fun YamlMap.map(key: String): YamlMap = checkNotNull(get<YamlMap>(key)) { "No map at $key" }

    private fun YamlMap.list(key: String): YamlList = checkNotNull(get<YamlList>(key)) { "No list at $key" }

    private fun YamlMap.text(key: String): String = checkNotNull(getScalar(key)) { "No scalar at $key" }.content

    private fun YamlList.texts(): List<String> = items.map { (it as YamlScalar).content }

    private fun YamlMap.keys(): List<String> = entries.keys.map { it.content }

    private fun serialNames(serializer: KSerializer<*>): List<String> =
        (0 until serializer.descriptor.elementsCount).map { serializer.descriptor.getElementName(it) }

    private fun requiredNames(serializer: KSerializer<*>): List<String> {
        val d = serializer.descriptor
        return (0 until d.elementsCount).filterNot { d.isElementOptional(it) }.map { d.getElementName(it) }
    }

    @Test
    fun `the schema uses JSON Schema 2020-12 and allows no unknown fields`() {
        assertThat(schema.text("\$schema")).isEqualTo("https://json-schema.org/draft/2020-12/schema")
        assertThat(schema.text("type")).isEqualTo("object")
        assertThat(schema.text("additionalProperties")).isEqualTo("false")
    }

    @Test
    fun `the schema requires the listed fields and the model agrees`() {
        assertThat(schema.list("required").texts()).containsExactlyElementsIn(AnalyzerSamples.REQUIRED_FIELDS).inOrder()
        assertThat(schema.list("required").texts()).containsExactlyElementsIn(requiredNames(AnalyzerDescriptor.serializer()))
    }

    @Test
    fun `the schema lists the same fields as the model`() {
        assertThat(properties.keys()).containsExactlyElementsIn(serialNames(AnalyzerDescriptor.serializer()))
        assertThat(properties.keys()).containsAtLeast(
            "optional",
            "unavailable",
            "min_install_level",
            "fp_note",
            "signal_class",
            "incident_type",
            "implementation",
            "budget_ms",
        )
    }

    @Test
    fun `nested objects list the same fields as the model`() {
        assertThat(properties.map("strings").map("properties").keys())
            .containsExactlyElementsIn(serialNames(AnalyzerStrings.serializer()))
        assertThat(properties.map("strings").list("required").texts())
            .containsExactlyElementsIn(requiredNames(AnalyzerStrings.serializer()))
        val transition = properties.map("transitions").map("items")
        assertThat(transition.map("properties").keys()).containsExactlyElementsIn(serialNames(Transition.serializer()))
        assertThat(transition.list("required").texts()).containsExactlyElementsIn(requiredNames(Transition.serializer()))
        assertThat(defs.map("emit").map("properties").keys()).containsExactlyElementsIn(serialNames(Emit.serializer()))
        assertThat(defs.map("signalMapping").map("properties").keys())
            .containsExactlyElementsIn(serialNames(SignalMapping.serializer()))
        assertThat(defs.map("signalMapping").list("required").texts())
            .containsExactlyElementsIn(requiredNames(SignalMapping.serializer()))
        assertThat(defs.map("signalMapping").list("required").texts()).containsExactly("key", "raw", "incident_type")
        assertThat(properties.map("signals").text("type")).isEqualTo("array")
        assertThat(transition.map("properties").keys()).containsExactly("from", "on", "if", "after", "emit", "to").inOrder()
        assertThat(defs.map("after").text("description")).contains(After.MAX_EVENTS.toString())
        val changelog = properties.map("changelog").map("items")
        assertThat(changelog.map("properties").keys()).containsExactlyElementsIn(serialNames(ChangelogEntry.serializer()))
        val source = properties.map("sources").map("items")
        assertThat(source.map("properties").keys()).containsExactlyElementsIn(serialNames(SourceRef.serializer()))
        assertThat(source.list("required").texts()).containsExactlyElementsIn(requiredNames(SourceRef.serializer()))
        val unavailable = properties.map("unavailable").map("items")
        assertThat(unavailable.map("properties").keys())
            .containsExactlyElementsIn(serialNames(UnavailableReason.serializer()))
    }

    @Test
    fun `the schema enum values match the model`() {
        assertThat(properties.map("kind").list("enum").texts())
            .containsExactlyElementsIn(serialNames(AnalyzerKind.serializer())).inOrder()
        assertThat(properties.map("test").list("enum").texts())
            .containsExactlyElementsIn(serialNames(RateTest.serializer())).inOrder()
        assertThat(properties.map("min_confidence").list("enum").texts())
            .containsExactlyElementsIn(MinConfidence.entries.map { it.name }).inOrder()
        assertThat(properties.map("min_install_level").list("enum").texts())
            .containsExactlyElementsIn(InstallLevel.entries.map { it.name }).inOrder()
        assertThat(properties.map("tiers").map("items").list("enum").texts())
            .containsExactlyElementsIn(Tier.entries.map { it.name }).inOrder()
        // The gate list and the per-reason gate lists share one gate ID definition.
        assertThat(properties.map("gates").map("items").text("\$ref")).isEqualTo("#/\$defs/gateId")
        assertThat(defs.map("gateId").list("enum").texts())
            .containsExactlyElementsIn(GateId.entries.map { it.id }).inOrder()
        assertThat(properties.map("unavailable").map("items").map("properties").map("state").list("enum").texts())
            .containsExactlyElementsIn(serialNames(UnavailableState.serializer())).inOrder()
        assertThat(defs.map("severity").list("enum").texts())
            .containsExactlyElementsIn(RawSeverity.entries.map { it.name }).inOrder()
        assertThat(defs.map("signalClass").list("enum").texts())
            .containsExactlyElementsIn(SignalClass.entries.map { it.name }).inOrder()
        assertThat(defs.map("signalClass").list("enum").texts()).contains("CORROBORATION")
        assertThat(defs.map("incidentType").list("enum").texts())
            .containsExactlyElementsIn(IncidentType.entries.map { it.name }).inOrder()
    }

    @Test
    fun `the schema patterns and limits match the model`() {
        assertThat(defs.map("stringRef").text("pattern")).isEqualTo(StringRef.PATTERN.pattern)
        assertThat(defs.map("pluginId").text("pattern")).isEqualTo(FeatureDescriptor.ID_PATTERN.pattern)
        assertThat(defs.map("pluginId").map("not").text("pattern"))
            .isEqualTo(FeatureDescriptor.REQUIREMENT_NUMBER_PATTERN.pattern)
        assertThat(defs.map("capabilityId").text("pattern")).isEqualTo(CapabilityId.PATTERN.pattern)
        assertThat(defs.map("eventType").list("enum").texts()).containsExactlyElementsIn(EventTypeNames.ALL).inOrder()
        assertThat(defs.map("name").text("pattern")).isEqualTo(AnalyzerDescriptor.NAME_PATTERN.pattern)
        assertThat(properties.map("implementation").text("pattern"))
            .isEqualTo(AnalyzerDescriptor.IMPLEMENTATION_PATTERN.pattern)
        assertThat(properties.map("sources").map("items").map("properties").map("url").text("pattern"))
            .isEqualTo(AnalyzerDescriptor.URL_PATTERN.pattern)
        assertThat(properties.map("budget_ms").text("default")).isEqualTo(AnalyzerDescriptor.DEFAULT_BUDGET_MS.toString())
        assertThat(properties.map("budget_ms").text("maximum")).isEqualTo(AnalyzerDescriptor.MAX_BUDGET_MS.toString())
        assertThat(defs.map("guardExpr").text("maxLength")).isEqualTo(GuardExpr.MAX_LENGTH.toString())
    }

    @Test
    fun `the schema states the kind rules`() {
        val rules = schema.list("allOf").items.map { it as YamlMap }
        fun ruleFor(kind: String): YamlMap = rules.first { rule ->
            rule.get<YamlMap>("if")?.get<YamlMap>("properties")?.get<YamlMap>("kind")?.getScalar("const")?.content == kind &&
                rule.get<YamlMap>("if")?.get<YamlMap>("not") == null
        }
        assertThat(ruleFor("sequence").map("then").list("required").texts()).containsExactly("states", "transitions")
        assertThat(ruleFor("rate").map("then").list("required").texts())
            .containsExactly("metric", "baseline", "test", "threshold")
        val signals = rules.first { it.get<YamlList>("anyOf") != null }.list("anyOf").items.map { (it as YamlMap).list("required").texts() }
        assertThat(signals).containsExactly(listOf("signals"), listOf("signal_class", "incident_type"))
        val pair = schema.map("dependentRequired")
        assertThat(pair.list("signal_class").texts()).containsExactly("incident_type")
        assertThat(pair.list("incident_type").texts()).containsExactly("signal_class")
    }

    @Test
    fun `the grammar resource names every function and the limits`() {
        val grammar = resource(AnalyzerDescriptorYaml.GRAMMAR_RESOURCE)
        for (name in listOf(
            "seen", "count", "homePlmn", "homeNetwork", "roaming", "recentLongDisconnect", "twoGNormalHere",
            "familiarArea", "attachWindow", "securityState", "selfInducedNetTypeChange",
            "baseline", "tail", "ratio",
        )) {
            assertThat(grammar).contains("\"$name\"")
        }
        assertThat(grammar).contains("at most 64 tree nodes")
        assertThat(grammar).contains("depth of at most 16")
        assertThat(grammar).contains("${GuardExpr.MAX_LENGTH} characters")
    }

    @Test
    fun `no schema text holds a requirement number`() {
        val pattern = Regex("\\b(ST|TK|EP|R|DET|ENF|SAF|EMG|PRD)-[0-9]")
        for (path in listOf(
            AnalyzerDescriptorYaml.SCHEMA_RESOURCE,
            AnalyzerDescriptorYaml.GRAMMAR_RESOURCE,
            AnalyzerConfigYaml.SCHEMA_RESOURCE,
        )) {
            assertThat(pattern.containsMatchIn(resource(path))).isFalse()
        }
    }
}
