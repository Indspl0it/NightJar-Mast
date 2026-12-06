package dev.nightjar.mast.detection.analyzer_versioning.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigKind
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerConfigYaml
import dev.nightjar.mast.detection.analyzers.support.moduleFile
import dev.nightjar.mast.detection.incident_correlator.unit.ConfigYaml
import dev.nightjar.mast.detection.incident_correlator.unit.bool
import dev.nightjar.mast.detection.incident_correlator.unit.resourceRef
import dev.nightjar.mast.detection.incident_correlator.unit.stringTexts
import dev.nightjar.mast.detection.incident_correlator.unit.text
import dev.nightjar.mast.detection.incident_correlator.unit.texts
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The descriptor version lint with the rules of `analyzer-versioning.yaml`, on every shipped
 * descriptor and on broken copies of one.
 */
class DescriptorVersionLintTest {
    private val config = ConfigYaml.read("analyzer-versioning")
    private val requireFields = config.texts("require_fields")
    private val perVersion = config.bool("changelog_entry_per_version")

    private fun lint(text: String, fileName: String = NULL_CIPHER) =
        DescriptorVersionLint.problems(fileName, text, requireFields, perVersion)

    private val sample: String by lazy { DescriptorVersionLint.shipped().getValue(NULL_CIPHER) }

    // The version line of the shipped descriptor. The tests read it, so a new version needs no edit here.
    private val versionLine = Regex("(?m)^version: ([0-9]+)$")
    private val shippedVersion: Int by lazy {
        checkNotNull(versionLine.find(sample)) { "No version line in $NULL_CIPHER" }.groupValues[1].toInt()
    }

    @Test
    fun `the lint config names the design rules`() {
        val header = AnalyzerConfigYaml.readHeader(ConfigYaml.text("analyzer-versioning"))
        assertThat(header.kind).isEqualTo(AnalyzerConfigKind.LINT_CONFIG)
        assertThat(header.id).isEqualTo("analyzer_versioning")

        assertThat(requireFields).containsExactly("id", "version", "changelog").inOrder()
        assertThat(config.bool("version_monotonic")).isTrue()
        assertThat(config.text("version_monotonic_against")).isEqualTo("previous_release_manifest")
        assertThat(perVersion).isTrue()
        assertThat(config.bool("rescore_keeps_history")).isTrue()

        val rescored = resourceRef(config.text("rescored_text"))
        assertThat(rescored).isEqualTo("analyzer_versioning_rescored")
        val text = stringTexts("analyzer_versioning").getValue(rescored)
        assertThat(text).contains("%1\$d")
        assertThat(text).contains("%2\$d")
        assertThat(text).contains("%3\$s")
    }

    @Test
    fun `every shipped descriptor passes the lint`() {
        val files = DescriptorVersionLint.shipped()
        assertThat(files).isNotEmpty()
        val problems = files.flatMap { (name, text) -> lint(text, name) }
        assertWithMessage("lint problems").that(problems).isEmpty()
    }

    @Test
    fun `a descriptor with no id fails`() {
        val broken = sample.replace(Regex("(?m)^id: .*$"), "")
        assertThat(broken).isNotEqualTo(sample)
        assertThat(lint(broken)).contains("$NULL_CIPHER: the field \"id\" is missing")
    }

    @Test
    fun `a descriptor whose version is not a whole number fails`() {
        for (bad in listOf("1.5", "one", "0", "-2")) {
            val broken = sample.replace(versionLine, "version: $bad")
            assertWithMessage(bad).that(broken).isNotEqualTo(sample)
            assertWithMessage(bad).that(lint(broken))
                .contains("$NULL_CIPHER: the version \"$bad\" is not a whole number of 1 or more")
        }
        val missing = sample.replace(versionLine, "")
        assertThat(lint(missing)).contains("$NULL_CIPHER: the field \"version\" is missing")
    }

    @Test
    fun `a descriptor with no changelog entry for its version fails`() {
        val broken = sample.replace(versionLine, "version: ${shippedVersion + 1}")
        val problems = lint(broken)

        assertThat(problems).isNotEmpty()
        assertThat(problems.any { it.contains("changelog") }).isTrue()

        val noChangelog = sample.replace(Regex("(?m)^changelog:"), "history:")
        assertThat(lint(noChangelog)).contains("$NULL_CIPHER: the field \"changelog\" is missing")
    }

    @Test
    fun `a descriptor whose id does not match its file name fails`() {
        assertThat(lint(sample, "other-name.yaml")).contains("other-name.yaml: the id \"null_cipher\" does not match the file name")
    }

    @Test
    fun `no shipped descriptor has a lower version than the previous release`() {
        val manifest = DescriptorVersionLint.readManifest(moduleFile(MANIFEST).readText())
        val current = DescriptorVersionLint.versions(DescriptorVersionLint.shipped())

        assertThat(manifest).isNotEmpty()
        assertWithMessage("lower versions").that(DescriptorVersionLint.lowerVersions(current, manifest)).isEmpty()
    }

    @Test
    fun `a lower version than the previous release fails, a higher one or a new analyzer passes`() {
        val previous = mapOf("null_cipher" to 2, "sib_flip_flop" to 1, "removed" to 4)

        assertThat(DescriptorVersionLint.lowerVersions(mapOf("null_cipher" to 1), previous))
            .containsExactly("null_cipher: version 1 is lower than 2 in the previous release")
        assertThat(DescriptorVersionLint.lowerVersions(mapOf("null_cipher" to 2, "sib_flip_flop" to 3, "new_one" to 1), previous))
            .isEmpty()
    }

    @Test
    fun `a bad manifest line fails`() {
        for (bad in listOf("null_cipher", "null_cipher x", "null_cipher 0", "Null 1", "a 1 2", "a 1\na 2")) {
            assertThrows(AssertionError::class.java) { DescriptorVersionLint.readManifest(bad) }
        }
        assertThat(DescriptorVersionLint.readManifest("# comment\n\nnull_cipher 3\n")).containsExactly("null_cipher", 3)
    }

    private companion object {
        const val NULL_CIPHER = "null-cipher.yaml"
        const val MANIFEST = "src/test/resources/analyzer_versioning/unit/previous-release-manifest.txt"
    }
}
