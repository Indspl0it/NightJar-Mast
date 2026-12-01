package dev.nightjar.mast.core.api.feature

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import kotlinx.serialization.KSerializer
import org.junit.Test

/**
 * Checks that the JSON Schema and the Kotlin model describe the same file format.
 * JSON is valid YAML, so the YAML parser reads the schema.
 */
class FeatureDescriptorSchemaTest {

    private val schema: YamlMap = run {
        val resource = FeatureDescriptorYaml::class.java.getResourceAsStream(FeatureDescriptorYaml.SCHEMA_RESOURCE)
        val stream = checkNotNull(resource) { "Schema resource is missing" }
        val text = stream.reader(Charsets.UTF_8).use { it.readText() }
        Yaml.default.parseToYamlNode(text) as YamlMap
    }

    private val properties: YamlMap = schema.map("properties")

    private fun YamlMap.map(key: String): YamlMap = checkNotNull(get<YamlMap>(key)) { "No map at $key" }

    private fun YamlMap.list(key: String): YamlList = checkNotNull(get<YamlList>(key)) { "No list at $key" }

    private fun YamlMap.text(key: String): String = checkNotNull(getScalar(key)) { "No scalar at $key" }.content

    private fun YamlList.texts(): List<String> = items.map { (it as YamlScalar).content }

    private fun YamlMap.keys(): List<String> = entries.keys.map { it.content }

    private fun serialNames(serializer: KSerializer<*>): List<String> =
        (0 until serializer.descriptor.elementsCount).map { serializer.descriptor.getElementName(it) }

    @Test
    fun `the schema uses JSON Schema 2020-12 and allows no unknown fields`() {
        assertThat(schema.text("\$schema")).isEqualTo("https://json-schema.org/draft/2020-12/schema")
        assertThat(schema.text("type")).isEqualTo("object")
        assertThat(schema.text("additionalProperties")).isEqualTo("false")
    }

    @Test
    fun `the schema requires the same fields as the model`() {
        val modelDescriptor = FeatureDescriptor.serializer().descriptor
        val modelRequired = (0 until modelDescriptor.elementsCount)
            .filterNot { modelDescriptor.isElementOptional(it) }
            .map { modelDescriptor.getElementName(it) }

        assertThat(schema.list("required").texts()).containsExactly(
            "id",
            "kind",
            "category",
            "title",
            "summary",
            "requires",
            "min_install_level",
            "status",
            "per_sim",
            "cost",
            "revert",
            "presets",
            "shield",
        )
        assertThat(schema.list("required").texts()).containsExactlyElementsIn(modelRequired)
    }

    @Test
    fun `the schema lists the same fields as the model`() {
        assertThat(properties.keys()).containsExactlyElementsIn(serialNames(FeatureDescriptor.serializer()))
    }

    @Test
    fun `an enforcement feature needs a cost, a revert type and an action`() {
        val rule = schema.list("allOf").items.single() as YamlMap
        val condition = rule.map("if")
        val then = rule.map("then")

        assertThat(condition.map("properties").map("kind").text("const")).isEqualTo("enforcement")
        assertThat(then.list("required").texts()).containsAtLeast("cost", "revert", "action_ids")
        val thenProperties = then.map("properties")
        assertThat(thenProperties.map("cost").list("required").texts()).contains("impact")
        assertThat(thenProperties.map("revert").list("required").texts()).contains("type")
        assertThat(thenProperties.map("action_ids").text("minItems")).isEqualTo("1")
    }

    @Test
    fun `the schema enum values match the model`() {
        assertThat(properties.map("kind").list("enum").texts())
            .containsExactlyElementsIn(serialNames(FeatureKind.serializer())).inOrder()
        assertThat(properties.map("category").list("enum").texts())
            .containsExactlyElementsIn(serialNames(FeatureCategory.serializer())).inOrder()
        assertThat(properties.map("status").list("enum").texts())
            .containsExactlyElementsIn(serialNames(FeatureStatus.serializer())).inOrder()
        assertThat(properties.map("min_install_level").list("enum").texts())
            .containsExactlyElementsIn(InstallLevel.entries.map { it.name }).inOrder()
        assertThat(properties.map("tiers").map("items").list("enum").texts())
            .containsExactlyElementsIn(Tier.entries.map { it.name }).inOrder()
        assertThat(properties.map("cost").map("properties").map("impact").list("enum").texts())
            .containsExactlyElementsIn(serialNames(CostImpact.serializer())).inOrder()
        assertThat(properties.map("revert").map("properties").map("type").list("enum").texts())
            .containsExactlyElementsIn(serialNames(RevertType.serializer())).inOrder()
        assertThat(properties.map("shield").map("properties").map("group").list("enum").texts())
            .containsExactlyElementsIn(serialNames(ShieldGroup.serializer())).inOrder()
    }

    @Test
    fun `the schema patterns match the model`() {
        val defs = schema.map("\$defs")

        assertThat(defs.map("stringRef").text("pattern")).isEqualTo(StringRef.PATTERN.pattern)
        assertThat(defs.map("pluginId").text("pattern")).isEqualTo(FeatureDescriptor.ID_PATTERN.pattern)
        assertThat(defs.map("pluginId").map("not").text("pattern"))
            .isEqualTo(FeatureDescriptor.REQUIREMENT_NUMBER_PATTERN.pattern)
        assertThat(defs.map("capabilityId").text("pattern")).isEqualTo(CapabilityId.PATTERN.pattern)
    }

    @Test
    fun `the schema preset values match the model`() {
        val choices: List<YamlNode> = schema.map("\$defs").map("presetValue").list("oneOf").items
        val words = (choices[0] as YamlMap).list("enum").texts()
        val intervalPattern = (choices[1] as YamlMap).text("pattern")
        val modePattern = (choices[2] as YamlMap).text("pattern")

        assertThat(words).containsExactlyElementsIn(PresetValue.fixedValues.map { it.text }).inOrder()
        assertThat(intervalPattern)
            .isEqualTo("^" + PresetValue.INTERVAL_PREFIX + PresetValue.DURATION_PATTERN.pattern.removePrefix("^"))
        assertThat(modePattern)
            .isEqualTo("^" + PresetValue.MODE_PREFIX + PresetValue.KEY_PATTERN.pattern.removePrefix("^"))
    }
}
