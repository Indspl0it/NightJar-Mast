package dev.nightjar.mast.enforcement.features

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.enforcement.descriptor.ActionDescriptorLoader
import dev.nightjar.mast.enforcement.descriptor.DirectoryActionSource
import org.junit.Test
import java.io.File

/**
 * The CI check of the enforcement feature catalogue in `assets/features`.
 *
 * Every file must load through the feature descriptor schema, every action descriptor must belong to
 * exactly one feature, and every string key must resolve in the module strings.
 */
class EnforcementFeatureDescriptorsTest {

    // Gradle runs unit tests in the module folder.
    private val featureDir = File("src/main/assets/${FeatureDescriptorSource.ASSET_DIRECTORY}")
    private val actionDir = File("src/main/assets/actions")
    private val valuesDir = File("src/main/res/values")

    private val featureFiles: List<File> by lazy {
        featureDir.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }
    }

    private val features: List<FeatureDescriptor> by lazy {
        featureFiles.map { file -> FeatureDescriptorYaml.decode(file.readText(Charsets.UTF_8)) }
    }

    private val actionIds: Set<String> by lazy {
        actionDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".yaml") }
            .map { file ->
                val match = ACTION_ID.find(file.readText(Charsets.UTF_8))
                checkNotNull(match) { "No id line in ${file.name}" }.groupValues[1]
            }
            .toSet()
    }

    private val stringKeys: Set<String> by lazy {
        valuesDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".xml") }
            .flatMap { file -> STRING_NAME.findAll(file.readText(Charsets.UTF_8)).map { it.groupValues[1] }.toList() }
            .toSet()
    }

    private val stringValues: Map<String, String> by lazy {
        valuesDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".xml") }
            .flatMap { file ->
                STRING_VALUE.findAll(file.readText(Charsets.UTF_8)).map { it.groupValues[1] to it.groupValues[2] }.toList()
            }
            .toMap()
    }

    @Test
    fun `every file loads through the schema and has the file name of its id`() {
        assertWithMessage("The feature folder is missing: ${featureDir.absolutePath}")
            .that(featureDir.isDirectory)
            .isTrue()
        assertThat(featureFiles).isNotEmpty()
        featureFiles.forEach { file ->
            val descriptor = try {
                FeatureDescriptorYaml.decode(file.readText(Charsets.UTF_8))
            } catch (e: Exception) {
                throw AssertionError("${file.name} does not load: ${e.message}", e)
            }
            assertWithMessage("File name of ${descriptor.id}")
                .that(file.name)
                .isEqualTo(FeatureDescriptorSource.fileNameFor(descriptor.id))
        }
    }

    @Test
    fun `every feature is an enforcement feature with a unique id`() {
        features.forEach { assertWithMessage(it.id).that(it.kind).isEqualTo(FeatureKind.ENFORCEMENT) }
        assertThat(features.map { it.id }).containsNoDuplicates()
    }

    @Test
    fun `each action has exactly one feature and every action id exists`() {
        assertThat(actionIds).isNotEmpty()
        val owners = features.flatMap { feature -> feature.actionIds.map { it to feature.id } }
            .groupBy({ it.first }, { it.second })
        actionIds.forEach { action ->
            assertWithMessage("Features that name the action $action")
                .that(owners[action].orEmpty())
                .hasSize(1)
        }
        assertWithMessage("Action IDs with no action descriptor")
            .that(owners.keys - actionIds)
            .isEmpty()
    }

    @Test
    fun `each feature has the id of its action`() {
        features.forEach { feature ->
            assertWithMessage(feature.id).that(feature.actionIds).containsExactly(feature.id)
        }
    }

    @Test
    fun `every string key resolves in the module strings`() {
        features.forEach { feature ->
            val refs = listOfNotNull(
                feature.title,
                feature.summary,
                feature.cost.text,
                feature.revert.text,
                feature.honestLimit,
                feature.falsePositive,
            )
            refs.forEach { ref ->
                val key = ref.value.removePrefix("@string/")
                assertWithMessage("${feature.id}: string $key").that(stringKeys).contains(key)
            }
        }
    }

    @Test
    fun `every feature states an honest limit`() {
        features.forEach { assertWithMessage(it.id).that(it.honestLimit).isNotNull() }
    }

    @Test
    fun `every capability is in the catalogue and the radio write flag matches it`() {
        features.forEach { feature ->
            val caps = feature.requires.all + feature.requires.any
            assertWithMessage("${feature.id} needs at least one capability").that(caps).isNotEmpty()
            caps.forEach { cap ->
                assertWithMessage("${feature.id}: ${cap.value}").that(CapabilityCatalog[cap]).isNotNull()
            }
            val writes = caps.any { CapabilityCatalog[it]?.radioWrite == true }
            assertWithMessage("${feature.id}: safety_radio_write").that(feature.safetyRadioWrite).isEqualTo(writes)
        }
    }

    @Test
    fun `the install level is never lower than the capabilities need`() {
        features.forEach { feature ->
            feature.requires.all.forEach { cap ->
                val needed = checkNotNull(CapabilityCatalog[cap]).minInstallLevel
                assertWithMessage("${feature.id}: ${cap.value}")
                    .that(feature.minInstallLevel)
                    .isAtLeast(needed)
            }
            if (feature.requires.any.isNotEmpty()) {
                val lowest = feature.requires.any.minOf { checkNotNull(CapabilityCatalog[it]).minInstallLevel }
                assertWithMessage("${feature.id}: any").that(feature.minInstallLevel).isAtLeast(lowest)
            }
        }
    }

    @Test
    fun `every action states the install level of its feature`() {
        val byId = features.associateBy { it.id }
        val actions = ActionDescriptorLoader(DirectoryActionSource(actionDir)).load().descriptors
        assertThat(actions).isNotEmpty()
        actions.forEach { action ->
            val feature = byId[action.featureId] ?: return@forEach
            assertWithMessage("${action.id}: install level")
                .that(action.minInstallLevel.name)
                .isEqualTo(feature.minInstallLevel.name)
        }
    }

    @Test
    fun `a change that needs a modem restart says so in its revert text`() {
        // No one-tap undo exists. A change that starts only after a modem restart is a radio write, and
        // its revert text tells the user that the restore also needs a restart.
        features.filter { it.restartRequired }.forEach { feature ->
            assertWithMessage(feature.id).that(feature.safetyRadioWrite).isTrue()
            val key = feature.revert.text.key
            assertWithMessage("${feature.id} revert text $key").that(stringValues[key].orEmpty().lowercase())
                .contains("restart")
        }
    }

    @Test
    fun `the folder holds only feature files`() {
        val others = featureFiles.map { it.name }.filterNot { it.endsWith(".yaml") }
        assertThat(others).isEmpty()
    }

    private companion object {
        val ACTION_ID = Regex("""(?m)^id:\s*([a-z0-9_]+)\s*$""")
        val STRING_NAME = Regex("""<string\s+name="([a-z0-9_]+)"""")
        val STRING_VALUE = Regex("""<string\s+name="([a-z0-9_]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
    }
}
