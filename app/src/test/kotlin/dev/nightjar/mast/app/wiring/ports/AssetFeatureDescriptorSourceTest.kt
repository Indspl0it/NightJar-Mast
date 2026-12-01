package dev.nightjar.mast.app.wiring.ports

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.Cost
import dev.nightjar.mast.core.api.feature.CostImpact
import dev.nightjar.mast.core.api.feature.FeatureCategory
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException

class AssetFeatureDescriptorSourceTest {
    /** Catalogue files in memory. */
    private class MemoryFiles(val files: MutableMap<String, String> = linkedMapOf()) : FeatureCatalogFiles {
        var failList = false
        var lists = 0

        override fun list(): List<String> {
            lists++
            if (failList) throw IOException("no assets")
            return files.keys.toList()
        }

        override fun read(name: String, maxBytes: Int): String? {
            val text = files[name] ?: throw IOException("missing $name")
            return text.takeIf { it.toByteArray().size <= maxBytes }
        }
    }

    private fun descriptor(id: String) = FeatureDescriptor(
        id = id,
        kind = FeatureKind.ENFORCEMENT,
        category = FeatureCategory.NET_TYPE_CIPHER_POLICY,
        title = StringRef("@string/ports_test_title"),
        summary = StringRef("@string/ports_test_summary"),
        requires = CapabilityRequirement(all = setOf(CapabilityId("ctl.radio.power"))),
        minInstallLevel = InstallLevel.L1,
        status = FeatureStatus.PROVEN,
        perSim = true,
        cost = Cost(StringRef("@string/ports_test_cost"), CostImpact.COVERAGE_LOSS),
        revert = Revert(RevertType.AUTOMATIC, StringRef("@string/ports_test_revert")),
        presets = Presets(PresetValue.Off, PresetValue.On, PresetValue.On),
        shield = Shield(visible = true, group = ShieldGroup.COMMON, order = 0),
        actionIds = listOf("${id}_action"),
    )

    private fun yaml(id: String) = FeatureDescriptorYaml.encode(descriptor(id))

    @Test
    fun `the catalogue loads every valid feature file`() = runTest {
        val files = MemoryFiles(linkedMapOf("block-2g.yaml" to yaml("block_2g"), "block-3g.yaml" to yaml("block_3g")))
        val source = AssetFeatureDescriptorSource(files, Dispatchers.Unconfined)

        val loaded = source.descriptors()

        assertThat(loaded.map { it.id }).containsExactly("block_2g", "block_3g").inOrder()
        assertThat(loaded.first()).isEqualTo(descriptor("block_2g"))
    }

    @Test
    fun `files that are not valid, misnamed, repeated, too large or not yaml are left out`() = runTest {
        val files = MemoryFiles(
            linkedMapOf(
                "block-2g.yaml" to yaml("block_2g"),
                "broken.yaml" to "id: [",
                "wrong-name.yaml" to yaml("block_3g"),
                "large.yaml" to "#".repeat(AssetFeatureDescriptorSource.MAX_FILE_BYTES + 1),
                "readme.txt" to "not a feature",
            ),
        )

        val loaded = AssetFeatureDescriptorSource(files, Dispatchers.Unconfined).descriptors()

        assertThat(loaded.map { it.id }).containsExactly("block_2g")
    }

    @Test
    fun `the catalogue is read once and kept`() = runTest {
        val files = MemoryFiles(linkedMapOf("block-2g.yaml" to yaml("block_2g")))
        val source = AssetFeatureDescriptorSource(files, Dispatchers.Unconfined)

        source.descriptors()
        files.files.clear()

        assertThat(source.descriptors().map { it.id }).containsExactly("block_2g")
        assertThat(files.lists).isEqualTo(1)
    }

    @Test
    fun `a folder that cannot be listed gives nothing now and is tried again`() = runTest {
        val files = MemoryFiles(linkedMapOf("block-2g.yaml" to yaml("block_2g"))).apply { failList = true }
        val source = AssetFeatureDescriptorSource(files, Dispatchers.Unconfined)

        assertThat(source.descriptors()).isEmpty()
        files.failList = false
        assertThat(source.descriptors().map { it.id }).containsExactly("block_2g")
    }

    @Test
    fun `an empty catalogue folder gives an empty catalogue`() = runTest {
        assertThat(AssetFeatureDescriptorSource(MemoryFiles(), Dispatchers.Unconfined).descriptors()).isEmpty()
    }
}
