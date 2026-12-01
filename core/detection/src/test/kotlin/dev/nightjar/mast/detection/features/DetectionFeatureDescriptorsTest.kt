package dev.nightjar.mast.detection.features

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.core.api.feature.RevertType
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import org.junit.Test
import java.io.File

/**
 * The CI check of the detector and platform feature catalogue in `assets/features`.
 *
 * Every file must load through the feature descriptor schema, every analyzer descriptor must belong
 * to exactly one detector feature, and every string key must resolve in the module strings.
 * A detector only watches: it needs no radio control and changes no setting.
 */
class DetectionFeatureDescriptorsTest {

    // Gradle runs unit tests in the module folder.
    private val featureDir = File("src/main/assets/${FeatureDescriptorSource.ASSET_DIRECTORY}")
    private val analyzerDir = File("src/main/assets/analyzers")
    private val valuesDir = File("src/main/res/values")

    private val featureFiles: List<File> by lazy {
        featureDir.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }
    }

    private val features: List<FeatureDescriptor> by lazy {
        featureFiles.map { file -> FeatureDescriptorYaml.decode(file.readText(Charsets.UTF_8)) }
    }

    private val detectors: List<FeatureDescriptor> by lazy { features.filter { it.kind == FeatureKind.DETECTOR } }

    /** Analyzer id to the feature id that its descriptor names. */
    private val analyzers: Map<String, String> by lazy {
        analyzerDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".yaml") }
            .associate { file ->
                val text = file.readText(Charsets.UTF_8)
                val id = checkNotNull(ID_LINE.find(text)) { "No id line in ${file.name}" }.groupValues[1]
                val feature = checkNotNull(FEATURE_LINE.find(text)) { "No feature_id in ${file.name}" }.groupValues[1]
                id to feature
            }
    }

    private val stringKeys: Set<String> by lazy {
        valuesDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".xml") }
            .flatMap { file -> STRING_NAME.findAll(file.readText(Charsets.UTF_8)).map { it.groupValues[1] }.toList() }
            .toSet()
    }

    @Test
    fun `every file loads through the schema and has the file name of its id`() {
        assertWithMessage("The feature folder is missing: ${featureDir.absolutePath}")
            .that(featureDir.isDirectory)
            .isTrue()
        assertThat(featureFiles).isNotEmpty()
        featureFiles.forEach { file ->
            assertWithMessage("Not a feature file").that(file.name).endsWith(".yaml")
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
    fun `every feature is a detector or a platform feature with a unique id`() {
        features.forEach { feature ->
            assertWithMessage(feature.id).that(feature.kind).isAnyOf(FeatureKind.DETECTOR, FeatureKind.PLATFORM)
        }
        assertThat(features.map { it.id }).containsNoDuplicates()
    }

    @Test
    fun `every analyzer id is in exactly one feature and every named analyzer exists`() {
        assertThat(analyzers).isNotEmpty()
        val owners = features.flatMap { feature -> feature.analyzerIds.map { it to feature.id } }
            .groupBy({ it.first }, { it.second })
        analyzers.keys.forEach { analyzer ->
            assertWithMessage("Features that name the analyzer $analyzer")
                .that(owners[analyzer].orEmpty())
                .hasSize(1)
        }
        assertWithMessage("Analyzer IDs with no analyzer descriptor")
            .that(owners.keys - analyzers.keys)
            .isEmpty()
    }

    @Test
    fun `the feature of an analyzer is the feature that its descriptor names`() {
        detectors.forEach { feature ->
            assertWithMessage(feature.id).that(feature.analyzerIds).isNotEmpty()
            feature.analyzerIds.forEach { analyzer ->
                assertWithMessage("feature_id of $analyzer").that(analyzers[analyzer]).isEqualTo(feature.id)
            }
        }
    }

    @Test
    fun `platform features name no action`() {
        features.filter { it.kind == FeatureKind.PLATFORM }.forEach { feature ->
            assertWithMessage(feature.id).that(feature.actionIds).isEmpty()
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
    fun `a detector only watches`() {
        detectors.forEach { feature ->
            val caps = feature.requires.all + feature.requires.any
            assertWithMessage("${feature.id} needs a capability").that(caps).isNotEmpty()
            assertWithMessage(feature.id).that(feature.safetyRadioWrite).isFalse()
            assertWithMessage(feature.id).that(feature.actionIds).isEmpty()
            assertWithMessage(feature.id).that(feature.revert.type).isEqualTo(RevertType.NONE)
            assertWithMessage(feature.id).that(feature.restartRequired).isFalse()
        }
    }

    private companion object {
        val ID_LINE = Regex("""(?m)^id:\s*([a-z0-9_]+)\s*$""")
        val FEATURE_LINE = Regex("""(?m)^feature_id:\s*([a-z0-9_]+)\s*$""")
        val STRING_NAME = Regex("""<string\s+name="([a-z0-9_]+)"""")
    }
}
