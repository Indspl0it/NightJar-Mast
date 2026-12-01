package dev.nightjar.mast.dal.registry.resolve

import dev.nightjar.mast.core.api.feature.Cost
import dev.nightjar.mast.core.api.feature.CostImpact
import dev.nightjar.mast.core.api.feature.FeatureCategory
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.feature.Presets
import dev.nightjar.mast.core.api.feature.Revert
import dev.nightjar.mast.core.api.feature.RevertType
import dev.nightjar.mast.core.api.feature.Shield
import dev.nightjar.mast.core.api.feature.ShieldGroup
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.registry.capability.CapabilityMerger
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.capability.MergedAvailability
import java.io.File

/** Feature descriptors, plug-ins and merged maps for the resolution tests. */
internal object ResolveFixtures {
    private val TEXT = StringRef("@string/feature_test_text")

    /** A valid detector descriptor. Only the parts that resolution reads are parameters. */
    fun feature(
        id: String = "test_feature",
        all: Set<CapabilityId> = emptySet(),
        any: Set<CapabilityId> = emptySet(),
        minLevel: InstallLevel = InstallLevel.L1,
        title: String = "@string/feature_test_title",
        kind: FeatureKind = FeatureKind.DETECTOR,
    ): FeatureDescriptor = FeatureDescriptor(
        id = id,
        kind = kind,
        category = FeatureCategory.CIPHER,
        title = StringRef(title),
        summary = TEXT,
        requires = CapabilityRequirement(all = all, any = any),
        minInstallLevel = minLevel,
        status = FeatureStatus.FEASIBLE,
        perSim = false,
        cost = Cost(TEXT, CostImpact.NONE),
        revert = Revert(RevertType.NONE, TEXT),
        presets = Presets(PresetValue.Off, PresetValue.On, PresetValue.On),
        shield = Shield(visible = false, group = ShieldGroup.COMMON, order = 0),
    )

    /** The merged map for [inputs]. */
    fun merged(inputs: MergeInputs): Map<CapabilityId, MergedAvailability> = CapabilityMerger.merge(inputs).availability

    /** A plug-in that has only registration data. */
    class TestPlugin(id: String, version: Int = 1, apiLevels: IntRange) : Plugin {
        override val meta: PluginMeta = PluginMeta(id, version, apiLevels, emptySet(), emptySet())
    }

    /** The reason strings file of this module, found from the test working folder upwards. */
    fun reasonStringsFile(): File {
        val paths = listOf(
            "src/main/res/values/strings_registry_reasons.xml",
            "dal/registry/src/main/res/values/strings_registry_reasons.xml",
        )
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            for (path in paths) {
                val candidate = File(dir, path)
                if (candidate.isFile) return candidate
            }
            dir = dir.parentFile
        }
        error("strings_registry_reasons.xml not found above ${File("").absolutePath}")
    }
}
