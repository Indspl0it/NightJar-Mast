package dev.nightjar.mast.core.api.feature

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes

class FeatureDescriptorYamlTest {

    /** The required top-level fields, in the order the file format lists them. */
    private val requiredFields = listOf(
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

    /** The sample 2G block feature, one YAML block for each top-level field. */
    private val block2gFields: Map<String, String> = linkedMapOf(
        "id" to "id: block_2g",
        "kind" to "kind: enforcement",
        "category" to "category: net_type_cipher_policy",
        "title" to "title: \"@string/block_2g_title\"",
        "summary" to "summary: \"@string/block_2g_summary\"",
        "requires" to """
            requires:
              all: [ctl.net_type.disable_2g]
              any: [sys.root, sys.boot_module]
        """.trimIndent(),
        "min_install_level" to "min_install_level: L1",
        "tiers" to "tiers: [T1, T2, T3, T4]",
        "status" to "status: proven",
        "per_sim" to "per_sim: true",
        "cost" to """
            cost:
              text: "@string/block_2g_cost"
              impact: coverage_loss
        """.trimIndent(),
        "revert" to """
            revert:
              type: automatic
              text: "@string/block_2g_revert"
        """.trimIndent(),
        "restart_required" to "restart_required: false",
        "presets" to """
            presets:
              watch: suggest
              guard: on_where_available
              lockdown: "on"
        """.trimIndent(),
        "shield" to """
            shield:
              visible: true
              group: common
              order: 10
        """.trimIndent(),
        "action_ids" to "action_ids: [block_2g]",
        "safety_radio_write" to "safety_radio_write: true",
        "honest_limit" to "honest_limit: \"@string/block_2g_honest_limit\"",
        "false_positive" to "false_positive: \"@string/block_2g_false_positive\"",
    )

    private fun yamlOf(fields: Map<String, String>): String = fields.values.joinToString(separator = "\n")

    private fun block2g(): FeatureDescriptor = FeatureDescriptorYaml.decode(yamlOf(block2gFields))

    @Test
    fun `the 2G block sample decodes and has no problems`() {
        val descriptor = block2g()

        assertThat(descriptor.problems()).isEmpty()
        assertThat(descriptor.id).isEqualTo("block_2g")
        assertThat(descriptor.kind).isEqualTo(FeatureKind.ENFORCEMENT)
        assertThat(descriptor.category).isEqualTo(FeatureCategory.NET_TYPE_CIPHER_POLICY)
        assertThat(descriptor.title.key).isEqualTo("block_2g_title")
        assertThat(descriptor.summary).isEqualTo(StringRef("@string/block_2g_summary"))
        assertThat(descriptor.requires.all).containsExactly(CapabilityId("ctl.net_type.disable_2g"))
        assertThat(descriptor.requires.any)
            .containsExactly(CapabilityId("sys.root"), CapabilityId("sys.boot_module"))
        assertThat(descriptor.minInstallLevel).isEqualTo(InstallLevel.L1)
        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3, Tier.T4)
        assertThat(descriptor.status).isEqualTo(FeatureStatus.PROVEN)
        assertThat(descriptor.perSim).isTrue()
        assertThat(descriptor.cost).isEqualTo(Cost(StringRef("@string/block_2g_cost"), CostImpact.COVERAGE_LOSS))
        assertThat(descriptor.revert).isEqualTo(Revert(RevertType.AUTOMATIC, StringRef("@string/block_2g_revert")))
        assertThat(descriptor.presets)
            .isEqualTo(Presets(PresetValue.Suggest, PresetValue.OnWhereAvailable, PresetValue.On))
        assertThat(descriptor.shield).isEqualTo(Shield(visible = true, group = ShieldGroup.COMMON, order = 10))
        assertThat(descriptor.actionIds).containsExactly("block_2g")
        assertThat(descriptor.safetyRadioWrite).isTrue()
        assertThat(descriptor.honestLimit?.key).isEqualTo("block_2g_honest_limit")
        assertThat(descriptor.falsePositive?.key).isEqualTo("block_2g_false_positive")
        assertThat(descriptor.restartRequired).isFalse()
        assertThat(descriptor.researchOnly).isFalse()
    }

    @Test
    fun `every required field is required`() {
        for (field in requiredFields) {
            val yaml = yamlOf(block2gFields.filterKeys { it != field })

            val error = assertFailsWith<FeatureDescriptorException>("missing $field must fail") {
                FeatureDescriptorYaml.decode(yaml)
            }
            assertThat(error.problems.map { it.path }).contains(field)
        }
    }

    @Test
    fun `optional fields can be left out and take their defaults`() {
        val optionalFields = setOf(
            "tiers",
            "safety_radio_write",
            "honest_limit",
            "false_positive",
            "restart_required",
        )
        // A detector needs no action, so the action list can be left out too.
        val fields = block2gFields.filterKeys { it !in optionalFields && it != "action_ids" } +
            ("kind" to "kind: detector")

        val descriptor = FeatureDescriptorYaml.decode(yamlOf(fields))

        assertThat(descriptor.tiers).isEmpty()
        assertThat(descriptor.actionIds).isEmpty()
        assertThat(descriptor.analyzerIds).isEmpty()
        assertThat(descriptor.safetyRadioWrite).isFalse()
        assertThat(descriptor.honestLimit).isNull()
        assertThat(descriptor.falsePositive).isNull()
        assertThat(descriptor.restartRequired).isFalse()
        assertThat(descriptor.researchOnly).isFalse()
    }

    @Test
    fun `the required and optional field sets match the file format`() {
        val serialDescriptor = FeatureDescriptor.serializer().descriptor
        val required = (0 until serialDescriptor.elementsCount)
            .filterNot { serialDescriptor.isElementOptional(it) }
            .map { serialDescriptor.getElementName(it) }
        val optional = (0 until serialDescriptor.elementsCount)
            .filter { serialDescriptor.isElementOptional(it) }
            .map { serialDescriptor.getElementName(it) }

        assertThat(required).containsExactlyElementsIn(requiredFields)
        assertThat(optional).containsExactly(
            "tiers",
            "action_ids",
            "analyzer_ids",
            "safety_radio_write",
            "honest_limit",
            "false_positive",
            "restart_required",
            "research_only",
        )
    }

    @Test
    fun `an enforcement feature without an action fails at action_ids`() {
        val yaml = yamlOf(block2gFields.filterKeys { it != "action_ids" })

        val error = assertFailsWith<FeatureDescriptorException> { FeatureDescriptorYaml.decode(yaml) }

        assertThat(error.problems.map { it.path }).containsExactly("action_ids")
    }

    @Test
    fun `an enforcement feature with an empty action list fails at action_ids`() {
        val yaml = yamlOf(block2gFields + ("action_ids" to "action_ids: []"))

        val error = assertFailsWith<FeatureDescriptorException> { FeatureDescriptorYaml.decode(yaml) }

        assertThat(error.problems.map { it.path }).containsExactly("action_ids")
    }

    @Test
    fun `an enforcement feature needs a revert type`() {
        val yaml = yamlOf(
            block2gFields + ("revert" to "revert:\n  text: \"@string/block_2g_revert\""),
        )

        val error = assertFailsWith<FeatureDescriptorException> { FeatureDescriptorYaml.decode(yaml) }

        assertThat(error.problems.single().path).isEqualTo("revert.type")
    }

    @Test
    fun `a removed emergency field is refused`() {
        val yaml = yamlOf(
            block2gFields + ("emergency" to "emergency:\n  behaviour: os_exempt\n  text: \"@string/block_2g_emergency\""),
        )

        assertFailsWith<FeatureDescriptorException> { FeatureDescriptorYaml.decode(yaml) }
    }

    @Test
    fun `an enforcement feature needs a cost impact`() {
        val yaml = yamlOf(block2gFields + ("cost" to "cost:\n  text: \"@string/block_2g_cost\""))

        val error = assertFailsWith<FeatureDescriptorException> { FeatureDescriptorYaml.decode(yaml) }

        assertThat(error.problems.single().path).isEqualTo("cost.impact")
    }

    @Test
    fun `a detector without an action is valid`() {
        val fields = block2gFields.filterKeys { it != "action_ids" } + ("kind" to "kind: detector")

        val descriptor = FeatureDescriptorYaml.decode(yamlOf(fields))

        assertThat(descriptor.kind).isEqualTo(FeatureKind.DETECTOR)
        assertThat(descriptor.problems()).isEmpty()
    }

    @Test
    fun `an unknown field fails`() {
        val yaml = yamlOf(block2gFields + ("colour" to "colour: red"))

        assertFailsWith<FeatureDescriptorException> { FeatureDescriptorYaml.decode(yaml) }
    }

    @Test
    fun `an id that looks like a requirement number fails`() {
        // Made-up numbers in the shape of requirement numbers. No real requirement has these numbers.
        for (id in listOf("det_99", "enf99", "st_99_99")) {
            val yaml = yamlOf(block2gFields + ("id" to "id: $id"))

            val error = assertFailsWith<FeatureDescriptorException>("id $id must fail") {
                FeatureDescriptorYaml.decode(yaml)
            }
            assertThat(error.problems.map { it.path }).containsExactly("id")
        }
    }

    @Test
    fun `an id that is not lower snake case fails`() {
        for (id in listOf("Block2g", "block-2g", "_block", "block__2g")) {
            val yaml = yamlOf(block2gFields + ("id" to "id: \"$id\""))

            val error = assertFailsWith<FeatureDescriptorException>("id $id must fail") {
                FeatureDescriptorYaml.decode(yaml)
            }
            assertThat(error.problems.map { it.path }).containsExactly("id")
        }
    }

    @Test
    fun `a duplicate action id fails`() {
        val yaml = yamlOf(block2gFields + ("action_ids" to "action_ids: [block_2g, block_2g]"))

        val error = assertFailsWith<FeatureDescriptorException> { FeatureDescriptorYaml.decode(yaml) }

        assertThat(error.problems.map { it.path }).containsExactly("action_ids")
    }

    @Test
    fun `a negative shield order fails`() {
        val yaml = yamlOf(
            block2gFields + ("shield" to "shield:\n  visible: true\n  group: common\n  order: -1"),
        )

        val error = assertFailsWith<FeatureDescriptorException> { FeatureDescriptorYaml.decode(yaml) }

        assertThat(error.problems.map { it.path }).containsExactly("shield.order")
    }

    @Test
    fun `text that is not a string reference fails`() {
        val yaml = yamlOf(block2gFields + ("title" to "title: Block 2G"))

        assertFailsWith<FeatureDescriptorException> { FeatureDescriptorYaml.decode(yaml) }
    }

    @Test
    fun `a capability that is not a capability ID fails`() {
        val yaml = yamlOf(block2gFields + ("requires" to "requires:\n  all: [disable_2g]"))

        assertFailsWith<FeatureDescriptorException> { FeatureDescriptorYaml.decode(yaml) }
    }

    @Test
    fun `an unknown enum value fails`() {
        val yaml = yamlOf(block2gFields + ("category" to "category: weather"))

        assertFailsWith<FeatureDescriptorException> { FeatureDescriptorYaml.decode(yaml) }
    }

    @Test
    fun `encode then decode gives an equal descriptor`() {
        val original = block2g().copy(
            analyzerIds = listOf("network_downgrade"),
            presets = Presets(PresetValue.Detect, PresetValue.Interval(15.minutes), PresetValue.Mode("strict")),
            researchOnly = true,
            restartRequired = true,
        )

        val decoded = FeatureDescriptorYaml.decode(FeatureDescriptorYaml.encode(original))

        assertThat(decoded).isEqualTo(original)
    }

    @Test
    fun `encode leaves out null optional text and decode reads it back as null`() {
        val original = block2g().copy(honestLimit = null, falsePositive = null)

        val yaml = FeatureDescriptorYaml.encode(original)
        val decoded = FeatureDescriptorYaml.decode(yaml)

        assertThat(yaml).doesNotContain("honest_limit")
        assertThat(yaml).doesNotContain("false_positive")
        assertThat(yaml).doesNotContain("null")
        assertThat(decoded).isEqualTo(original)
        assertThat(decoded.honestLimit).isNull()
        assertThat(decoded.falsePositive).isNull()
    }

    @Test
    fun `an explicit null for optional text fails`() {
        for (field in listOf("honest_limit", "false_positive")) {
            for (nullText in listOf("null", "~")) {
                val yaml = yamlOf(block2gFields + (field to "$field: $nullText"))

                assertFailsWith<FeatureDescriptorException>("$field: $nullText must fail") {
                    FeatureDescriptorYaml.decode(yaml)
                }
            }
        }
    }

    @Test
    fun `the descriptor file name comes from the id`() {
        assertThat(FeatureDescriptorSource.fileNameFor("block_2g")).isEqualTo("block-2g.yaml")
        assertThat(FeatureDescriptorSource.ASSET_GLOB)
            .isEqualTo("assets/${FeatureDescriptorSource.ASSET_DIRECTORY}/*.yaml")
    }
}
