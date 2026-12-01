package dev.nightjar.mast.enforcement.descriptor

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.MINIMAL
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.MODEM
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.NETWORK
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.replaceLine
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.sample
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.source
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.unreadable
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

/** Discovery, per-file rejection and plug-in binding of the action descriptor loader. */
class ActionDescriptorLoaderTest {

    private fun minimal(id: String): String =
        replaceLine(replaceLine(MINIMAL, "id:", "id: $id"), "feature_id:", "feature_id: $id")

    @Test
    fun theSampleFolderLoadsBothDescriptorsByGlob() {
        val result = ActionDescriptorLoader(DirectoryActionSource(DescriptorFixtures.samplesDir)).load()
        assertThat(result.descriptors.map { it.id }).containsExactly(MODEM, NETWORK).inOrder()
        assertThat(result.rejected).isEmpty()
        assertThat(result.ignored).isEqualTo(0)
        assertThat(result.listingError).isNull()
    }

    @Test
    fun onlyYamlFilesDirectlyInTheFolderAreRead() {
        val source = source(
            "schema.json" to "{}",
            ".hidden.yaml" to "id: x",
            "notes.yml" to "id: x",
            "minimal_action.yaml" to MINIMAL,
        )
        val result = ActionDescriptorLoader(source).load()
        assertThat(result.descriptors.map { it.id }).containsExactly("minimal_action")
        assertThat(result.ignored).isEqualTo(3)
        assertThat(result.rejected).isEmpty()
    }

    @Test
    fun theGlobIsCaseSensitiveAndHasNoPathSeparator() {
        assertThat(ActionDescriptorLoader.matchesGlob("block_2g.yaml")).isTrue()
        assertThat(ActionDescriptorLoader.matchesGlob("block_2g.YAML")).isFalse()
        assertThat(ActionDescriptorLoader.matchesGlob("sub/block_2g.yaml")).isFalse()
        assertThat(ActionDescriptorLoader.matchesGlob("sub\\block_2g.yaml")).isFalse()
        assertThat(ActionDescriptorLoader.matchesGlob(".yaml")).isFalse()
        assertThat(ActionDescriptorLoader.matchesGlob("")).isFalse()
    }

    @Test
    fun anInvalidFileIsRejectedAndTheOthersStillLoad() {
        val bad = replaceLine(minimal("bad_action"), "applies:", "applies: sometimes")
        val result = ActionDescriptorLoader(source("bad_action.yaml" to bad, "minimal_action.yaml" to MINIMAL)).load()
        assertThat(result.descriptors.map { it.id }).containsExactly("minimal_action")
        assertThat(result.rejected.map { it.source }).containsExactly("actions/bad_action.yaml")
        assertThat(result.rejected.single().messages.single()).startsWith("actions/bad_action.yaml: ")
    }

    @Test
    fun theFileNameMustBeTheId() {
        val result = ActionDescriptorLoader(source("other_name.yaml" to MINIMAL)).load()
        assertThat(result.descriptors).isEmpty()
        val problem = result.rejected.single().problems.single()
        assertThat(problem.path).isEqualTo("id")
        assertThat(problem.message).contains("minimal_action.yaml")
    }

    @Test
    fun aRepeatedIdKeepsTheFirstFileInNameOrder() {
        // Two sources can hold a file with the same name, for example two class-path roots.
        val source = ActionAssetSource {
            listOf(
                ActionAsset("b/minimal_action.yaml", "minimal_action.yaml") { ByteArrayInputStream(MINIMAL.toByteArray()) },
                ActionAsset("a/minimal_action.yaml", "minimal_action.yaml") { ByteArrayInputStream(MINIMAL.toByteArray()) },
            )
        }
        val result = ActionDescriptorLoader(source).load()
        assertThat(result.descriptors).hasSize(1)
        val rejected = result.rejected.single()
        assertThat(rejected.source).isEqualTo("b/minimal_action.yaml")
        assertThat(rejected.problems.single().message).contains("a/minimal_action.yaml")
    }

    @Test
    fun theResultDoesNotDependOnListingOrder() {
        val files = arrayOf(
            "minimal_action.yaml" to MINIMAL,
            "second_action.yaml" to minimal("second_action"),
            "broken_action.yaml" to "id: [",
        )
        val forward = ActionDescriptorLoader(source(*files)).load()
        val backward = ActionDescriptorLoader(source(*files.reversedArray())).load()
        assertThat(backward).isEqualTo(forward)
    }

    @Test
    fun unreadableEmptyLargeAndNonUtf8FilesAreRejected() {
        val source = ActionAssetSource {
            listOf(
                unreadable("unreadable.yaml"),
                ActionAsset("actions/empty.yaml", "empty.yaml") { ByteArrayInputStream(ByteArray(0)) },
                ActionAsset("actions/blank.yaml", "blank.yaml") { ByteArrayInputStream("  \n\t\n".toByteArray()) },
                ActionAsset("actions/large.yaml", "large.yaml") { ByteArrayInputStream(ByteArray(101) { 'a'.code.toByte() }) },
                ActionAsset("actions/latin1.yaml", "latin1.yaml") { ByteArrayInputStream(byteArrayOf(0x69, 0x64, 0x3A, 0x20, 0xE9.toByte())) },
            )
        }
        val result = ActionDescriptorLoader(source, maxFileBytes = 100).load()
        val messages = result.rejected.associate { it.source to it.problems.single().message }
        assertThat(messages["actions/unreadable.yaml"]).contains("cannot be read")
        assertThat(messages["actions/empty.yaml"]).contains("empty")
        assertThat(messages["actions/blank.yaml"]).contains("empty")
        assertThat(messages["actions/large.yaml"]).contains("larger than 100 bytes")
        assertThat(messages["actions/latin1.yaml"]).contains("UTF-8")
        assertThat(result.descriptors).isEmpty()
    }

    @Test
    fun aFileOfExactlyTheSizeLimitIsRead() {
        val bytes = MINIMAL.toByteArray(Charsets.UTF_8)
        val result = ActionDescriptorLoader(source("minimal_action.yaml" to MINIMAL), maxFileBytes = bytes.size).load()
        assertThat(result.descriptors).hasSize(1)
    }

    @Test
    fun aByteOrderMarkIsAllowed() {
        val withBom = "﻿" + MINIMAL
        val result = ActionDescriptorLoader(source("minimal_action.yaml" to withBom)).load()
        assertThat(result.descriptors.map { it.id }).containsExactly("minimal_action")
    }

    @Test
    fun deepFlowNestingIsRejectedBeforeParsing() {
        val deep = "$MINIMAL\nextra: " + "[".repeat(ActionYamlFlowDepth.MAX_DEPTH + 1) + "]".repeat(ActionYamlFlowDepth.MAX_DEPTH + 1)
        val problem = ActionDescriptorLoader(source("minimal_action.yaml" to deep)).load().rejected.single().problems.single()
        // MINIMAL has 12 lines, so the deep list is on line 13.
        assertThat(problem.path).isEqualTo("line 13")
        assertThat(problem.message).contains("more than 64 levels")
    }

    @Test
    fun filesAfterTheCountLimitAreRejected() {
        val result = ActionDescriptorLoader(
            source("a_action.yaml" to minimal("a_action"), "b_action.yaml" to minimal("b_action")),
            maxFiles = 1,
        ).load()
        assertThat(result.descriptors.map { it.id }).containsExactly("a_action")
        assertThat(result.rejected.single().source).isEqualTo("actions/b_action.yaml")
    }

    @Test
    fun aFolderThatCannotBeListedIsReportedNotThrown() {
        val failing = ActionAssetSource { throw IOException("no access") }
        val plugin = BindingPlugin("minimal_action", "minimal_action")
        val result = ActionDescriptorLoader(failing).load(listOf(plugin))
        assertThat(result.descriptors).isEmpty()
        assertThat(result.listingError).contains("no access")
        assertThat(result.unboundPlugins).containsExactly("minimal_action")
        val crashing = ActionAssetSource { throw IllegalStateException("bad source") }
        assertThat(ActionDescriptorLoader(crashing).load().listingError).contains("bad source")
    }

    @Test
    fun anAbsentFolderGivesNoDescriptors() {
        val result = ActionDescriptorLoader(DirectoryActionSource(java.io.File("does/not/exist"))).load()
        assertThat(result.descriptors).isEmpty()
        assertThat(result.rejected).isEmpty()
        assertThat(result.listingError).isNull()
    }

    @Test
    fun limitsBelowOneAreRefused() {
        val empty = source()
        assertThrows(IllegalArgumentException::class.java) { ActionDescriptorLoader(empty, maxFileBytes = 0) }
        assertThrows(IllegalArgumentException::class.java) { ActionDescriptorLoader(empty, maxFiles = 0) }
    }

    @Test
    fun aMatchingPluginKeepsTheDescriptor() {
        val plugins = listOf(
            BindingPlugin(NETWORK, NETWORK),
            BindingPlugin(MODEM, "sample_modem_hardening"),
        )
        val result = ActionDescriptorLoader(DirectoryActionSource(DescriptorFixtures.samplesDir)).load(plugins)
        assertThat(result.descriptors.map { it.id }).containsExactly(MODEM, NETWORK).inOrder()
        assertThat(result.rejected).isEmpty()
        assertThat(result.unboundPlugins).isEmpty()
    }

    @Test
    fun theFeatureIdMustMatchThePlugin() {
        val plugin = BindingPlugin("minimal_action", "another_feature")
        val result = ActionDescriptorLoader(source("minimal_action.yaml" to MINIMAL)).load(listOf(plugin))
        assertThat(result.descriptors).isEmpty()
        assertThat(result.rejected.single().problems.single().path).isEqualTo("feature_id")
    }

    @Test
    fun twoPluginsWithOneIdRejectTheDescriptor() {
        val plugins = listOf(
            BindingPlugin("minimal_action", "minimal_feature"),
            BindingPlugin("minimal_action", "minimal_feature"),
        )
        val result = ActionDescriptorLoader(source("minimal_action.yaml" to MINIMAL)).load(plugins)
        assertThat(result.descriptors).isEmpty()
        assertThat(result.rejected.single().problems.single().message).contains("2 action plug-ins")
    }

    @Test
    fun pluginsWithoutADescriptorAreReported() {
        val plugins = listOf(
            BindingPlugin("minimal_action", "minimal_feature"),
            BindingPlugin("orphan_b", "orphan_b"),
            BindingPlugin("orphan_a", "orphan_a"),
            BindingPlugin("orphan_a", "orphan_a"),
        )
        val result = ActionDescriptorLoader(source("minimal_action.yaml" to MINIMAL)).load(plugins)
        assertThat(result.descriptors.map { it.id }).containsExactly("minimal_action")
        assertThat(result.unboundPlugins).containsExactly("orphan_a", "orphan_b").inOrder()
    }

    @Test
    fun aDescriptorThatNoPluginImplementsIsRejected() {
        val other = BindingPlugin("other_action", "other_action")
        val result = ActionDescriptorLoader(source("minimal_action.yaml" to MINIMAL)).load(listOf(other))
        assertThat(result.descriptors).isEmpty()
        val problem = result.rejected.single().problems.single()
        assertThat(problem.path).isEqualTo("id")
        assertThat(problem.message).contains("No action plug-in has the ID \"minimal_action\"")
        assertThat(result.unboundPlugins).containsExactly("other_action")
    }

    @Test
    fun anEmptyPluginSetRejectsEveryDescriptor() {
        val result = ActionDescriptorLoader(DirectoryActionSource(DescriptorFixtures.samplesDir)).load(emptyList())
        assertThat(result.descriptors).isEmpty()
        assertThat(result.rejected.map { it.source.substringAfterLast(java.io.File.separatorChar) })
            .containsExactly("$MODEM.yaml", "$NETWORK.yaml")
            .inOrder()
    }

    @Test
    fun withoutPluginsNoBindingCheckRuns() {
        val result = ActionDescriptorLoader(source("minimal_action.yaml" to MINIMAL)).load()
        assertThat(result.descriptors).hasSize(1)
        assertThat(result.unboundPlugins).isEmpty()
    }

    @Test
    fun theSampleTextsLoadThroughAnInMemorySourceToo() {
        val result = ActionDescriptorLoader(source("$NETWORK.yaml" to sample(NETWORK), "$MODEM.yaml" to sample(MODEM))).load()
        assertThat(result.descriptors.map { it.id }).containsExactly(MODEM, NETWORK).inOrder()
        assertThat(result.descriptor(NETWORK)?.featureId).isEqualTo(NETWORK)
        assertThat(result.descriptor("absent")).isNull()
    }
}
