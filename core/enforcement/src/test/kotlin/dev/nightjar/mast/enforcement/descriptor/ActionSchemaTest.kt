package dev.nightjar.mast.enforcement.descriptor

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.CostImpact
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.RevertType
import dev.nightjar.mast.dal.api.capability.InstallLevel
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import org.junit.Test
import java.io.File

/**
 * Checks that `assets/actions/schema.json` and the Kotlin model describe the same file format.
 * JSON is valid YAML, so the YAML parser reads the schema.
 */
class ActionSchemaTest {

    // Gradle runs unit tests in the module folder.
    private val schemaFile = File("src/main/assets/${ActionDescriptorYaml.SCHEMA_ASSET}")

    private val schema: YamlMap by lazy {
        check(schemaFile.isFile) { "The schema file is missing: ${schemaFile.absolutePath}" }
        Yaml.default.parseToYamlNode(schemaFile.readText(Charsets.UTF_8)) as YamlMap
    }

    private val properties: YamlMap by lazy { schema.map("properties") }

    private fun YamlMap.map(key: String): YamlMap = checkNotNull(get<YamlMap>(key)) { "No map at $key" }

    private fun YamlMap.list(key: String): YamlList = checkNotNull(get<YamlList>(key)) { "No list at $key" }

    private fun YamlMap.text(key: String): String = checkNotNull(getScalar(key)) { "No scalar at $key" }.content

    private fun YamlList.texts(): List<String> = items.map { (it as YamlScalar).content }

    private fun YamlMap.keys(): List<String> = entries.keys.map { it.content }

    private fun YamlNode.asMap(): YamlMap = this as YamlMap

    private fun names(descriptor: SerialDescriptor): List<String> =
        (0 until descriptor.elementsCount).map { descriptor.getElementName(it) }

    private fun required(descriptor: SerialDescriptor): List<String> =
        (0 until descriptor.elementsCount).filterNot { descriptor.isElementOptional(it) }.map { descriptor.getElementName(it) }

    private fun serialNames(serializer: KSerializer<*>): List<String> = names(serializer.descriptor)

    private fun enumNames(serializer: KSerializer<*>): List<String> = serialNames(serializer)

    private fun enumOf(path: YamlMap): List<String> = path.list("enum").texts()

    @Test
    fun theSchemaUsesJsonSchema2020AndAllowsNoUnknownFields() {
        assertThat(schema.text("\$schema")).isEqualTo("https://json-schema.org/draft/2020-12/schema")
        assertThat(schema.text("type")).isEqualTo("object")
        assertThat(schema.text("additionalProperties")).isEqualTo("false")
        for (key in listOf("requires", "cost", "revert", "levels")) {
            assertThat(properties.map(key).text("additionalProperties")).isEqualTo("false")
        }
    }

    @Test
    fun theSchemaListsAndRequiresTheSameFieldsAsTheModel() {
        val model = ActionDescriptor.serializer().descriptor
        assertThat(properties.keys()).containsExactlyElementsIn(names(model))
        assertThat(schema.list("required").texts()).containsExactlyElementsIn(required(model))
        assertThat(required(model)).doesNotContain("proven_by")
    }

    @Test
    fun theNestedObjectsMatchTheModel() {
        val model = ActionDescriptor.serializer().descriptor
        for (key in listOf("cost", "revert", "levels")) {
            val child = model.getElementDescriptor(names(model).indexOf(key))
            val nested = properties.map(key)
            assertThat(nested.map("properties").keys()).containsExactlyElementsIn(names(child))
            assertThat(nested.list("required").texts()).containsExactlyElementsIn(required(child))
        }
        val requires = ActionRequires.serializer().descriptor
        assertThat(properties.map("requires").map("properties").keys()).containsExactlyElementsIn(names(requires))
    }

    @Test
    fun theEnumsMatchTheModel() {
        assertThat(enumOf(properties.map("min_install_level"))).containsExactlyElementsIn(InstallLevel.entries.map { it.name })
        assertThat(enumOf(properties.map("status"))).containsExactlyElementsIn(enumNames(FeatureStatus.serializer()))
        assertThat(enumOf(properties.map("applies"))).containsExactlyElementsIn(enumNames(Applies.serializer()))
        val cost = properties.map("cost").map("properties")
        assertThat(enumOf(cost.map("impact"))).containsExactlyElementsIn(enumNames(CostImpact.serializer()))
        val revert = properties.map("revert").map("properties")
        assertThat(enumOf(revert.map("type"))).containsExactlyElementsIn(enumNames(RevertType.serializer()))
    }

    @Test
    fun theLimitsMatchTheModel() {
        val defs = schema.map("\$defs")
        assertThat(defs.map("pluginId").text("maxLength")).isEqualTo(ActionDescriptor.MAX_ID_LENGTH.toString())
        val requires = properties.map("requires").map("properties")
        for (key in listOf("all", "any")) {
            assertThat(requires.map(key).text("maxItems")).isEqualTo(ActionDescriptor.MAX_CAPABILITIES.toString())
        }
    }

    @Test
    fun theSchemaStatesTheConditionalRules() {
        val rules = schema.list("allOf").items.map { it.asMap() }
        assertThat(rules).hasSize(3)
        val investigate = rules.first()
        assertThat(investigate.map("if").map("properties").map("status").text("const")).isEqualTo("investigate")
        assertThat(investigate.map("then").list("required").texts()).containsExactly("proven_by")
        assertThat(rules[1].map("if").map("properties").map("risky").text("const")).isEqualTo("true")
        assertThat(rules[2].map("if").map("properties").map("writes_efs2").text("const")).isEqualTo("true")
    }
}
