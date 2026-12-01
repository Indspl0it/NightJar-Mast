package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.app.wiring.capabilities.ControlClaims
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.registry.capability.DecisionSource
import dev.nightjar.mast.dal.registry.capability.MergedAvailability
import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.merge.PolicyMerge
import dev.nightjar.mast.policy.merge.Resolution
import dev.nightjar.mast.policy.model.PresetParser
import dev.nightjar.mast.policy.model.PresetSet
import dev.nightjar.mast.policy.model.PresetSetResult
import java.io.File
import org.junit.Test

/**
 * The Protect screen and the policy merge must call the same features unavailable. The test runs both
 * over every feature of the catalog and every preset entry, with all capabilities available, with each
 * capability unavailable alone, with each capability missing, and with none available.
 */
class FeatureAvailabilityAgreementTest {
    private val presets: PresetSet = run {
        fun text(level: String) = File("../core/policy/src/main/assets/presets/$level.json").readText()
        (PresetParser.parseSet(text("watch"), text("guard"), text("lockdown")) as PresetSetResult.Ok).presets
    }

    private val catalog: List<FeatureDescriptor> = File("../core").listFiles().orEmpty()
        .map { File(it, "src/main/assets/features") }
        .filter { it.isDirectory }
        .flatMap { dir -> dir.listFiles { f -> f.extension == "yaml" }.orEmpty().toList() }
        .map { FeatureDescriptorYaml.decode(it.readText()) }

    private fun merged(status: AvailabilityStatus): MergedAvailability = MergedAvailability(
        availability = Availability(status, ControlClaims.AVAILABLE.reasonKey, null, ControlClaims.AVAILABLE.confidence),
        providedBy = null,
        fallbacks = emptyList(),
        decidedBy = DecisionSource.CATALOG,
    )

    private fun agree(statuses: Map<CapabilityId, AvailabilityStatus>, label: String) {
        val screen = statuses.mapValues { merged(it.value) }
        val inputs = MergeInputs(
            sim = SimSlot(0),
            level = Level.GUARD,
            availability = statuses,
            installLevels = InstallLevel.entries.toSet(),
            requirements = catalog.associate { it.id to it.requires },
            nowMs = 0L,
        )
        val resolved = PolicyMerge.merge(presets, inputs).associateBy { it.key }
        for (feature in catalog) {
            val result = resolved[feature.id] ?: continue
            val onScreen = RegistryProtectionStateReader.met(feature.requires, screen)
            val merge = result.resolution !is Resolution.Unavailable
            assertWithMessage("${feature.id} with $label: screen available=$onScreen, merge available=$merge")
                .that(onScreen).isEqualTo(merge)
        }
    }

    @Test
    fun theScreenAndTheMergeAgreeForEveryFeatureOfTheCatalog() {
        val all = catalog.flatMap { it.requires.ids }.toSet() +
            presets.keys.flatMap { key -> Level.entries.flatMap { presets.forLevel(it).entry(key)?.capabilities.orEmpty() } }
        assertWithMessage("the catalog has features").that(catalog).isNotEmpty()
        agree(all.associateWith { AvailabilityStatus.AVAILABLE }, "every capability available")
        agree(all.associateWith { AvailabilityStatus.UNAVAILABLE }, "no capability available")
        agree(emptyMap(), "no capability known")
        for (one in all) {
            agree(all.associateWith { if (it == one) AvailabilityStatus.UNAVAILABLE else AvailabilityStatus.AVAILABLE }, "only ${one.value} unavailable")
            agree((all - one).associateWith { AvailabilityStatus.AVAILABLE }, "only ${one.value} missing")
        }
    }
}
