package dev.nightjar.mast.enforcement.descriptor

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.CostImpact
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.feature.RevertType
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.MINIMAL
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.MODEM
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.NETWORK
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.cap
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.removeLine
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.replaceLine
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.sampleDescriptor
import org.junit.Assert.assertThrows
import org.junit.Test

/** Decoding and the rules of one action descriptor. */
class ActionDescriptorYamlTest {

    private fun problemsOf(yaml: String): List<DescriptorProblem> =
        assertThrows(ActionDescriptorException::class.java) { ActionDescriptorYaml.decode(yaml) }.problems

    private fun paths(yaml: String): List<String> = problemsOf(yaml).map { it.path }

    @Test
    fun theLiveSampleDecodesWithEveryField() {
        val d = sampleDescriptor(NETWORK)
        assertThat(d.id).isEqualTo(NETWORK)
        assertThat(d.featureId).isEqualTo(NETWORK)
        assertThat(d.requirement.all).containsExactly(cap("ctl.net_type.disable_2g"))
        assertThat(d.requirement.any).isEmpty()
        assertThat(d.minInstallLevel).isEqualTo(InstallLevel.L1)
        assertThat(d.status).isEqualTo(FeatureStatus.PROVEN)
        assertThat(d.provenBy).isNull()
        assertThat(d.cost.text.value).isEqualTo("@string/sample_network_block_cost")
        assertThat(d.cost.impact).isEqualTo(CostImpact.COVERAGE_LOSS)
        assertThat(d.revert.type).isEqualTo(RevertType.AUTOMATIC)
        assertThat(d.applies).isEqualTo(Applies.LIVE)
        assertThat(d.needsModemRestart).isFalse()
        assertThat(d.risky).isFalse()
        assertThat(d.writesEfs2).isFalse()
        assertThat(d.levels.watch).isEqualTo(PresetValue.parse("off"))
        assertThat(d.levels.guard).isEqualTo(PresetValue.parse("on"))
        assertThat(d.levels.lockdown).isEqualTo(PresetValue.parse("on"))
    }

    @Test
    fun theModemSampleDecodesWithEveryField() {
        val d = sampleDescriptor(MODEM)
        assertThat(d.featureId).isEqualTo("sample_modem_hardening")
        assertThat(d.requirement.all).containsExactly(cap("ctl.nv.write"), cap("ctl.backup.partitions")).inOrder()
        assertThat(d.requirement.any).containsExactly(cap("ctl.modem.restart"), cap("ctl.nv.write_live")).inOrder()
        assertThat(d.minInstallLevel).isEqualTo(InstallLevel.L2)
        assertThat(d.status).isEqualTo(FeatureStatus.INVESTIGATE)
        assertThat(d.provenByCapability).isEqualTo(cap("oem.nv.mdt_disable"))
        assertThat(d.revert.type).isEqualTo(RevertType.USER_CONFIRMED)
        assertThat(d.applies).isEqualTo(Applies.ON_MODEM_RESTART)
        assertThat(d.needsModemRestart).isTrue()
        assertThat(d.risky).isTrue()
        assertThat(d.writesEfs2).isTrue()
        assertThat(d.levels.lockdown).isEqualTo(PresetValue.parse("mode:strict"))
    }

    @Test
    fun anUnmeasuredApplyTimeCountsAsARestart() {
        val d = ActionDescriptorYaml.decode(replaceLine(MINIMAL, "applies:", "applies: unknown"))
        assertThat(d.needsModemRestart).isTrue()
    }

    @Test
    fun encodeAndDecodeGiveTheSameDescriptor() {
        for (id in listOf(NETWORK, MODEM)) {
            val d = sampleDescriptor(id)
            assertThat(ActionDescriptorYaml.decode(ActionDescriptorYaml.encode(d))).isEqualTo(d)
        }
    }

    @Test
    fun anUnknownFieldIsRefused() {
        val problems = problemsOf("$MINIMAL\nextra_field: 1")
        assertThat(problems.single().message).contains("extra_field")
    }

    @Test
    fun anUnknownNestedFieldIsRefused() {
        val yaml = replaceLine(MINIMAL, "cost:", "cost: { text: \"@string/minimal_cost\", impact: none, colour: red }")
        assertThat(problemsOf(yaml).single().message).contains("colour")
    }

    @Test
    fun eachRequiredFieldIsNamedWhenMissing() {
        val required = listOf(
            "id:", "feature_id:", "requires:", "min_install_level:", "status:", "cost:", "revert:",
            "applies:", "risky:", "writes_efs2:", "levels:",
        )
        for (field in required) {
            val yaml = if (field == "requires:") {
                removeLine(removeLine(MINIMAL, "all:"), "requires:")
            } else {
                removeLine(MINIMAL, field)
            }
            val name = field.removeSuffix(":")
            assertThat(paths(yaml)).containsExactly(name)
        }
    }

    @Test
    fun aMissingNestedFieldHasItsFullPath() {
        val yaml = replaceLine(MINIMAL, "revert:", "revert: { type: automatic }")
        assertThat(paths(yaml)).containsExactly("revert.text")
    }

    @Test
    fun unknownEnumValuesAreRefused() {
        assertThat(problemsOf(replaceLine(MINIMAL, "applies:", "applies: sometimes"))).isNotEmpty()
        assertThat(problemsOf(replaceLine(MINIMAL, "status:", "status: done"))).isNotEmpty()
        assertThat(problemsOf(replaceLine(MINIMAL, "min_install_level:", "min_install_level: L4"))).isNotEmpty()
    }

    @Test
    fun aRemovedEmergencyFieldIsRefusedAsUnknown() {
        val yaml = MINIMAL + "\nemergency: { behaviour: os_exempt, text: \"@string/minimal_emergency\" }"
        assertThat(problemsOf(yaml).single().message).contains("emergency")
    }

    @Test
    fun aBadStringReferenceIsRefused() {
        val yaml = replaceLine(MINIMAL, "cost:", "cost: { text: \"Plain text\", impact: none }")
        assertThat(problemsOf(yaml)).isNotEmpty()
    }

    @Test
    fun aBadLevelValueIsRefused() {
        val yaml = replaceLine(MINIMAL, "levels:", "levels: { watch: \"off\", guard: sometimes, lockdown: \"on\" }")
        assertThat(problemsOf(yaml)).isNotEmpty()
    }

    @Test
    fun anAnchorOrAliasIsRefused() {
        val yaml = replaceLine(MINIMAL, "cost:", "cost: &c { text: \"@string/minimal_cost\", impact: none }")
        assertThat(problemsOf(yaml)).isNotEmpty()
    }

    @Test
    fun idsMustBeDescriptiveSnakeCase() {
        assertThat(paths(replaceLine(MINIMAL, "id:", "id: Block-2G"))).containsExactly("id")
        assertThat(paths(replaceLine(MINIMAL, "id:", "id: enf_01"))).containsExactly("id")
        assertThat(paths(replaceLine(MINIMAL, "feature_id:", "feature_id: tk10"))).containsExactly("feature_id")
        assertThat(paths(replaceLine(MINIMAL, "id:", "id: ${"a".repeat(65)}"))).containsExactly("id")
        // Exactly the limit is allowed.
        val atLimit = "a".repeat(ActionDescriptor.MAX_ID_LENGTH)
        assertThat(ActionDescriptorYaml.decode(replaceLine(MINIMAL, "id:", "id: $atLimit")).id).isEqualTo(atLimit)
    }

    @Test
    fun onlyCatalogCapabilityIdsAreAllowed() {
        val unknown = problemsOf(replaceLine(MINIMAL, "all:", "all: [ctl.net_type.disable_9g]"))
        assertThat(unknown.map { it.path }).containsExactly("requires.all[0]")
        assertThat(unknown.single().message).contains("not a capability ID in the catalog")
        val notAnId = problemsOf(replaceLine(MINIMAL, "all:", "all: [Block 2G]"))
        assertThat(notAnId.map { it.path }).containsExactly("requires.all[0]")
    }

    @Test
    fun anAliasIsRefusedWithTheCatalogId() {
        val aliases = dev.nightjar.mast.dal.api.capability.CapabilityAliases.load()
        val (label, target) = aliases.aliases.entries.first { it.key != it.value.value }
        val yaml = replaceLine(MINIMAL, "all:", "all: [\"$label\"]")
        val problem = problemsOf(yaml).single()
        assertThat(problem.path).isEqualTo("requires.all[0]")
        assertThat(problem.message).contains(target.value)
    }

    @Test
    fun anActionMustNeedACapability() {
        val yaml = replaceLine(MINIMAL, "all:", "all: []")
        assertThat(paths(yaml)).containsExactly("requires")
    }

    @Test
    fun aCapabilityMayNotRepeatOrBeInBothLists() {
        val repeated = replaceLine(MINIMAL, "all:", "all: [ctl.net_type.disable_2g, ctl.net_type.disable_2g]")
        assertThat(paths(repeated)).containsExactly("requires.all")
        val both = replaceLine(MINIMAL, "all:", "all: [ctl.net_type.disable_2g]\n  any: [ctl.net_type.disable_2g]")
        assertThat(paths(both)).containsExactly("requires")
    }

    @Test
    fun aLongCapabilityListIsRefused() {
        val ids = List(ActionDescriptor.MAX_CAPABILITIES + 1) { "ctl.net_type.disable_2g" }.joinToString()
        assertThat(paths(replaceLine(MINIMAL, "all:", "all: [$ids]"))).containsExactly("requires.all")
    }

    @Test
    fun investigateNeedsProvenByAndOnlyInvestigateHasIt() {
        val missing = replaceLine(MINIMAL, "status:", "status: investigate")
        assertThat(paths(missing)).containsExactly("proven_by")
        val extra = replaceLine(MINIMAL, "status:", "status: proven\nproven_by: oem.nv.mdt_disable")
        assertThat(paths(extra)).containsExactly("proven_by")
        val badProof = replaceLine(MINIMAL, "status:", "status: investigate\nproven_by: oem.nv.not_real")
        assertThat(paths(badProof)).containsExactly("proven_by")
        val good = replaceLine(MINIMAL, "status:", "status: investigate\nproven_by: oem.nv.mdt_disable")
        assertThat(ActionDescriptorYaml.decode(good).provenBy).isEqualTo("oem.nv.mdt_disable")
    }

    @Test
    fun riskyAndModemFileActionsNeedARevert() {
        val noRevert = replaceLine(MINIMAL, "revert:", "revert: { type: none, text: \"@string/minimal_revert\" }")
        assertThat(ActionDescriptorYaml.decode(noRevert).revert.type).isEqualTo(RevertType.NONE)
        assertThat(paths(replaceLine(noRevert, "risky:", "risky: true"))).containsExactly("revert.type")
        assertThat(paths(replaceLine(noRevert, "writes_efs2:", "writes_efs2: true"))).containsExactly("revert.type")
    }

    @Test
    fun aWrongTypeIsRefused() {
        assertThat(problemsOf(replaceLine(MINIMAL, "risky:", "risky: maybe"))).isNotEmpty()
        assertThat(problemsOf(replaceLine(MINIMAL, "all:", "all: ctl.net_type.disable_2g"))).isNotEmpty()
    }

    @Test
    fun emptyAndNonMapTextIsRefused() {
        assertThat(problemsOf("[]")).isNotEmpty()
        assertThat(problemsOf("just text")).isNotEmpty()
        assertThat(problemsOf("id: [unclosed")).isNotEmpty()
    }
}
