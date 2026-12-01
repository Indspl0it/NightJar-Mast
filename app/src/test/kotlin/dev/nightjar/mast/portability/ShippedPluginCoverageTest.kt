package dev.nightjar.mast.portability

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.enforcement.descriptor.ActionDescriptorLoader
import org.junit.Test
import java.io.File

/**
 * Every protective feature that a shipped preset switches on has an action plug-in. A feature with no
 * plug-in makes the reconciler report an unhandled feature on every phone.
 *
 * The unit tests have no Hilt graph, so a plug-in is found in the sources: a production Kotlin file
 * that mentions `ActionPlugin` and holds the action ID as a string. That is the way every plug-in of
 * the app names its ID. The set that this finds is the plug-in set that the test checks for size.
 */
class ShippedPluginCoverageTest {

    private val featureDirs = listOf(
        "core/enforcement/src/main/assets/features",
        "oem/oplus/src/main/assets/features",
    )

    private val features: List<FeatureDescriptor> by lazy {
        featureDirs.flatMap { dir ->
            RepoFiles.find(dir).listFiles().orEmpty().filter { it.name.endsWith(".yaml") }.sortedBy { it.name }
        }.map { FeatureDescriptorYaml.decode(it.readText(Charsets.UTF_8)) }
    }

    private val actionIds: List<String> by lazy {
        ActionDescriptorLoader(ShippedFeatures.actionSource()).load().descriptors.map { it.id }
    }

    private val pluginSources: List<String> by lazy {
        listOf("core", "oem", "app", "backend").flatMap { top ->
            RepoFiles.find(top).walkTopDown()
                .onEnter { it.name != "build" && it.name != "test" && it.name != "androidTest" }
                .filter { it.isFile && it.extension == "kt" }
                .map { it.readText(Charsets.UTF_8) }
                .filter { it.contains("ActionPlugin") }
                .toList()
        }
    }

    private fun hasPlugin(actionId: String): Boolean = pluginSources.any { it.contains("\"$actionId\"") }

    @Test
    fun `every enforcement feature that a preset switches on has a plug-in`() {
        val protective = features.filter { feature ->
            feature.kind == FeatureKind.ENFORCEMENT && feature.presets.let {
                listOf(it.watch, it.guard, it.lockdown).any { value -> value.text != "off" }
            }
        }
        assertThat(protective).isNotEmpty()
        for (feature in protective) {
            for (action in feature.actionIds) {
                assertWithMessage("${feature.id}: no plug-in serves action $action").that(hasPlugin(action)).isTrue()
            }
        }
    }

    @Test
    fun `the plug-in set has one plug-in for every action descriptor but the read-only explorer`() {
        // The NV explorer is a read tool that is off in every preset and is not an action plug-in.
        val withPlugin = actionIds.filter(::hasPlugin)
        assertThat(actionIds.filterNot(::hasPlugin)).containsExactly("nv_knob_explorer")
        assertThat(withPlugin).hasSize(EXPECTED_PLUGINS)
    }

    @Test
    fun `a feature with no action is not an enforcement feature`() {
        val readFeature = features.first { it.id == "oplus_fake_bs_list" }

        assertThat(readFeature.kind).isEqualTo(FeatureKind.PLATFORM)
        assertThat(readFeature.actionIds).isEmpty()
    }

    private companion object {
        const val EXPECTED_PLUGINS = 26
    }
}
