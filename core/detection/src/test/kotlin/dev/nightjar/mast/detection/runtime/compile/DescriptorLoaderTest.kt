package dev.nightjar.mast.detection.runtime.compile

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URL
import java.net.URLClassLoader
import java.util.Collections
import java.util.Enumeration
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class DescriptorLoaderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val compiler = CompileFixtures.compiler()

    private fun loader(source: AnalyzerAssetSource, maxFileBytes: Int = DescriptorLoader.DEFAULT_MAX_FILE_BYTES, maxFiles: Int = DescriptorLoader.DEFAULT_MAX_FILES) =
        DescriptorLoader(source, compiler, maxFileBytes, maxFiles)

    private fun rejectedPaths(result: LoadResult, source: String): List<String> =
        result.rejected.single { it.source == source }.problems.map { it.path }

    @Test
    fun globMatchesOnlyYamlFilesDirectlyInTheFolder() {
        assertThat(DescriptorLoader.matchesGlob("null-cipher.yaml")).isTrue()
        assertThat(DescriptorLoader.matchesGlob("a.yaml")).isTrue()
        assertThat(DescriptorLoader.matchesGlob(".hidden.yaml")).isFalse()
        assertThat(DescriptorLoader.matchesGlob(".yaml")).isFalse()
        assertThat(DescriptorLoader.matchesGlob("notes.txt")).isFalse()
        assertThat(DescriptorLoader.matchesGlob("upper.YAML")).isFalse()
        assertThat(DescriptorLoader.matchesGlob("short.yml")).isFalse()
        assertThat(DescriptorLoader.matchesGlob("sub/inner.yaml")).isFalse()
        assertThat(DescriptorLoader.matchesGlob("sub\\inner.yaml")).isFalse()
        assertThat(DescriptorLoader.matchesGlob("a.yaml.bak")).isFalse()
    }

    @Test
    fun loadsEveryValidDescriptorAndIgnoresOtherEntries() {
        val source = MapAssetSource.of(
            "identity-request-sequence.yaml" to CompileFixtures.IDENTITY_REQUEST_SEQUENCE,
            "null-cipher.yaml" to CompileFixtures.SIGNATURE,
            "rate-analyzer.yaml" to CompileFixtures.RATE,
            "README.txt" to "not a descriptor",
            ".draft.yaml" to "id: [",
        )
        val result = loader(source).load()
        assertThat(result.analyzers.map { it.id })
            .containsExactly("identity_exposure_rate", "identity_request_sequence", "null_cipher").inOrder()
        assertThat(result.rejected).isEmpty()
        assertThat(result.ignored).isEqualTo(2)
        assertThat(result.listingError).isNull()
        assertThat(result.analyzer("null_cipher")?.source).isEqualTo("analyzers/null-cipher.yaml")
        assertThat(result.analyzer("missing")).isNull()
    }

    @Test
    fun descriptorThatFailsTheSchemaIsRejectedWithItsFileNameAndOthersStillLoad() {
        val broken = CompileFixtures.SIGNATURE.lines().filterNot { it.startsWith("min_confidence:") }.joinToString("\n")
        val source = MapAssetSource.of(
            "broken.yaml" to broken,
            "rate-analyzer.yaml" to CompileFixtures.RATE,
        )
        val result = loader(source).load()
        assertThat(result.analyzers.map { it.id }).containsExactly("identity_exposure_rate")
        val rejected = result.rejected.single()
        assertThat(rejected.source).isEqualTo("analyzers/broken.yaml")
        assertThat(rejected.problems.map { it.path }).contains("min_confidence")
        assertThat(rejected.messages.first()).startsWith("analyzers/broken.yaml: min_confidence")
    }

    @Test
    fun descriptorWhoseGuardDoesNotCompileIsRejectedWithThePathOfTheGuard() {
        val bad = CompileFixtures.replaceLine(
            CompileFixtures.IDENTITY_REQUEST_SEQUENCE,
            "if:",
            "if: \"event.no_such_field == IMSI\"",
        )
        val result = loader(MapAssetSource.of("bad.yaml" to bad, "null-cipher.yaml" to CompileFixtures.SIGNATURE)).load()
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher")
        assertThat(result.rejected.single().messages.single()).startsWith("analyzers/bad.yaml: transitions[1].if: Position ")
    }

    @Test
    fun hostileDescriptorIsRejectedAtLoadTime() {
        // Redundant parentheses add no tree nodes, so 40 of them stay inside every limit. Forty
        // "!" operators make a tree 41 levels deep, above the depth limit of 16 (the even count
        // keeps the meaning of the guard).
        val deep = "!".repeat(40) + "attachWindow()"
        val deepYaml = CompileFixtures.replaceLine(CompileFixtures.IDENTITY_REQUEST_SEQUENCE, "if:", "if: \"$deep\"")
        val hugeLiteral = "event.identity_type == IMSI && \\\"" + "x".repeat(4000) + "\\\" == \\\"y\\\""
        val hugeYaml = CompileFixtures.replaceLine(CompileFixtures.IDENTITY_REQUEST_SEQUENCE, "if:", "if: \"$hugeLiteral\"")
        val source = MapAssetSource.of(
            "deep.yaml" to deepYaml,
            "huge.yaml" to hugeYaml,
            "null-cipher.yaml" to CompileFixtures.SIGNATURE,
        )
        val result = loader(source).load()
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher")
        assertThat(rejectedPaths(result, "analyzers/deep.yaml")).contains("transitions[1].if")
        assertThat(rejectedPaths(result, "analyzers/huge.yaml")).contains("transitions[1].if")
    }

    @Test
    fun deeplyNestedYamlIsRejectedNotACrash() {
        val nested = "id: " + "[".repeat(20_000) + "]".repeat(20_000)
        val result = loader(MapAssetSource.of("nested.yaml" to nested, "null-cipher.yaml" to CompileFixtures.SIGNATURE)).load()
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher")
        assertThat(result.rejected.map { it.source }).containsExactly("analyzers/nested.yaml")
        val problem = result.rejected.single().problems.single()
        assertThat(problem.path).isEqualTo("line 1")
        assertThat(problem.message).contains("more than 64 levels")
    }

    @Test
    fun flowNestingAtTheLimitPassesTheScanAndOneMoreIsRejected() {
        val atLimit = "id: " + "[".repeat(YamlFlowDepth.MAX_DEPTH) + "]".repeat(YamlFlowDepth.MAX_DEPTH)
        assertThat(YamlFlowDepth.scan(atLimit).maxDepth).isEqualTo(YamlFlowDepth.MAX_DEPTH)
        val overLimit = "id: x\nlist: " + "{a: ".repeat(YamlFlowDepth.MAX_DEPTH + 1) + "1" + "}".repeat(YamlFlowDepth.MAX_DEPTH + 1)
        val result = loader(MapAssetSource.of("deep-map.yaml" to overLimit)).load()
        val problem = result.rejected.single().problems.single()
        assertThat(problem.path).isEqualTo("line 2")
        assertThat(problem.message).contains("more than 64 levels")
    }

    @Test
    fun flowDepthScanIgnoresQuotesAndCommentsButNotApostrophesInWords() {
        assertThat(YamlFlowDepth.scan("a: \"[[[{{\"\nb: '[[[ it''s [[['\n").maxDepth).isEqualTo(0)
        assertThat(YamlFlowDepth.scan("a: 1 # [[[[[[\n# {{{{\nb: [x]\n").maxDepth).isEqualTo(1)
        assertThat(YamlFlowDepth.scan("a: \"say \\\"[[[\\\" now\"\n").maxDepth).isEqualTo(0)
        // The apostrophe in a word does not start a quote, so it cannot hide what follows.
        val hidden = YamlFlowDepth.scan("ref: Smith's notes " + "[".repeat(70))
        assertThat(hidden.maxDepth).isGreaterThan(YamlFlowDepth.MAX_DEPTH)
        // A hash inside a word is not a comment.
        assertThat(YamlFlowDepth.scan("a: x#[[").maxDepth).isEqualTo(2)
        assertThat(YamlFlowDepth.scan("a: [b, {c: [d]}]\ne: [f]").let { it.maxDepth to it.lineOfMax }).isEqualTo(3 to 1)
        assertThat(YamlFlowDepth.scan("")).isEqualTo(YamlFlowDepth.Result(0, 0))
        assertThat(YamlFlowDepth.scan("a: ]]]}}} [x]").maxDepth).isEqualTo(1)
    }

    @Test
    fun descriptorWithQuotedBracketsStillLoads() {
        val yaml = CompileFixtures.replaceLine(
            CompileFixtures.SIGNATURE,
            "- ref:",
            "- ref: \"3GPP TS 33.401 [[[[clause]]]] # not a comment\"",
        )
        val result = loader(MapAssetSource.of("null-cipher.yaml" to yaml)).load()
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher")
    }

    @Test
    fun unreadableRootIsReportedAndOtherRootsStillLoad() {
        val goodRoot = temp.newFolder("module-good")
        File(goodRoot, "assets/analyzers").mkdirs()
        File(goodRoot, "assets/analyzers/null-cipher.yaml").writeText(CompileFixtures.SIGNATURE)
        val good = File(goodRoot, "assets/analyzers").toURI().toURL()
        val missingDir = File(temp.root, "gone/assets/analyzers").toURI().toURL()
        val missingJar = URL("jar:" + File(temp.root, "missing.jar").toURI().toURL() + "!/assets/analyzers")
        val other = URL("http://example.invalid/assets/analyzers")
        val classLoader = object : ClassLoader(null) {
            override fun getResources(name: String): Enumeration<URL> =
                Collections.enumeration(listOf(missingDir, good, missingJar, other))
        }

        val listing = ClassPathAnalyzerSource(classLoader).list()
        assertThat(listing.assets.map { it.fileName }).containsExactly("null-cipher.yaml")
        assertThat(listing.unreadableRoots.map { it.name })
            .containsExactly(missingDir.toString(), missingJar.toString(), other.toString())

        val result = loader(ClassPathAnalyzerSource(classLoader)).load()
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher")
        assertThat(result.rejected.map { it.source }).containsExactly(missingDir.toString(), missingJar.toString(), other.toString())
        assertThat(result.rejected.all { it.problems.single().message.startsWith("The analyzer folder cannot be listed") }).isTrue()
        assertThat(result.listingError).isNull()
    }

    @Test
    fun nestedAliasBombIsRejectedBeforeExpansionAndOthersStillLoad() {
        // Each level refers to the level before it nine times: 9^9 strings if it were expanded.
        val levels = ('a'..'i').toList()
        val bomb = buildString {
            append("lol: &lol \"lol\"\n")
            var previous = "lol"
            for (level in levels) {
                append("$level: &$level [")
                append(List(9) { "*$previous" }.joinToString(separator = ", "))
                append("]\n")
                previous = level.toString()
            }
        }
        val source = MapAssetSource.of("bomb.yaml" to bomb, "null-cipher.yaml" to CompileFixtures.SIGNATURE)
        val result = loader(source).load()
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher")
        val message = result.rejected.single().messages.single()
        assertThat(message).startsWith("analyzers/bomb.yaml: ")
        assertThat(message).contains("anchors and aliases")
    }

    @Test
    fun anchorInAnOtherwiseValidDescriptorIsRejected() {
        val withAnchor = CompileFixtures.replaceLine(CompileFixtures.SIGNATURE, "version:", "version: &v 1")
        val result = loader(MapAssetSource.of("anchored.yaml" to withAnchor)).load()
        assertThat(result.analyzers).isEmpty()
        assertThat(result.rejected.single().messages.single()).contains("anchors and aliases")
    }

    @Test
    fun configFileInTheAnalyzerFolderIsRejectedNotACrash() {
        val config = "kind: correlation_config\nversion: 1\n"
        val result = loader(MapAssetSource.of("correlation.yaml" to config)).load()
        assertThat(result.analyzers).isEmpty()
        assertThat(result.rejected.single().source).isEqualTo("analyzers/correlation.yaml")
    }

    @Test
    fun unreadableEmptyAndNonUtf8FilesAreRejected() {
        val source = MapAssetSource(
            mapOf(
                "unreadable.yaml" to null,
                "empty.yaml" to ByteArray(0),
                "blank.yaml" to "  \n\n".toByteArray(),
                "binary.yaml" to byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x41),
                "null-cipher.yaml" to CompileFixtures.SIGNATURE.toByteArray(),
            ),
        )
        val result = loader(source).load()
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher")
        assertThat(result.rejected.map { it.source }).containsExactly(
            "analyzers/binary.yaml",
            "analyzers/blank.yaml",
            "analyzers/empty.yaml",
            "analyzers/unreadable.yaml",
        ).inOrder()
        assertThat(result.rejected.first { it.source.endsWith("binary.yaml") }.problems.single().message).contains("UTF-8")
        assertThat(result.rejected.first { it.source.endsWith("unreadable.yaml") }.problems.single().message).contains("synthetic read error")
    }

    @Test
    fun byteOrderMarkIsAccepted() {
        val withBom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + CompileFixtures.SIGNATURE.toByteArray()
        val result = loader(MapAssetSource(mapOf("null-cipher.yaml" to withBom))).load()
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher")
    }

    @Test
    fun fileOverTheSizeLimitIsRejectedWithoutReadingItAll() {
        val endless = EndlessStream()
        val source = AnalyzerAssetSource {
            AnalyzerListing(
                listOf(
                    AnalyzerAsset("analyzers/endless.yaml", "endless.yaml") { endless },
                    AnalyzerAsset("analyzers/null-cipher.yaml", "null-cipher.yaml") { CompileFixtures.SIGNATURE.byteInputStream() },
                ),
            )
        }
        val result = loader(source, maxFileBytes = 4096).load()
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher")
        assertThat(result.rejected.single().problems.single().message).contains("larger than 4096 bytes")
        assertThat(endless.bytesRead).isAtMost(4096L + 8192L)
    }

    @Test
    fun fileAtExactlyTheSizeLimitIsRead() {
        val bytes = CompileFixtures.SIGNATURE.toByteArray()
        val result = loader(MapAssetSource(mapOf("null-cipher.yaml" to bytes)), maxFileBytes = bytes.size).load()
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher")
        val tooSmall = loader(MapAssetSource(mapOf("null-cipher.yaml" to bytes)), maxFileBytes = bytes.size - 1).load()
        assertThat(tooSmall.analyzers).isEmpty()
    }

    @Test
    fun duplicateIdKeepsTheFirstFileByNameAndRejectsTheOther() {
        val source = MapAssetSource.of(
            "b-copy.yaml" to CompileFixtures.SIGNATURE,
            "a-original.yaml" to CompileFixtures.SIGNATURE,
        )
        val result = loader(source).load()
        assertThat(result.analyzers.single().source).isEqualTo("analyzers/a-original.yaml")
        val rejected = result.rejected.single()
        assertThat(rejected.source).isEqualTo("analyzers/b-copy.yaml")
        assertThat(rejected.problems.single().path).isEqualTo("id")
        assertThat(rejected.problems.single().message).contains("analyzers/a-original.yaml")
    }

    @Test
    fun filesOverTheCountLimitAreRejectedAndNotOpened() {
        val source = MapAssetSource.of(
            "a.yaml" to CompileFixtures.SIGNATURE,
            "b.yaml" to CompileFixtures.RATE,
            "c.yaml" to CompileFixtures.TIMERS,
        )
        val result = loader(source, maxFiles = 2).load()
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher", "identity_exposure_rate")
        assertThat(result.rejected.single().source).isEqualTo("analyzers/c.yaml")
        assertThat(source.opened).isEqualTo(2)
    }

    @Test
    fun resultDoesNotDependOnListingOrder() {
        val files = listOf(
            "z.yaml" to CompileFixtures.SIGNATURE,
            "a.yaml" to CompileFixtures.SIGNATURE,
            "m.yaml" to CompileFixtures.RATE,
            "bad.yaml" to "id: [",
        )
        val forward = loader(MapAssetSource.of(*files.toTypedArray())).load()
        val backward = loader(MapAssetSource.of(*files.reversed().toTypedArray())).load()
        assertThat(backward.analyzers.map { it.source }).isEqualTo(forward.analyzers.map { it.source })
        assertThat(backward.rejected).isEqualTo(forward.rejected)
    }

    @Test
    fun listingErrorIsReportedAndNothingIsLoaded() {
        val result = loader(AnalyzerAssetSource { throw IOException("no assets") }).load(mapOf("cloned_cell" to ClonedCellTestAnalyzer()))
        assertThat(result.analyzers).isEmpty()
        assertThat(result.listingError).contains("no assets")
        assertThat(result.unboundKotlin).containsExactly("cloned_cell")

        val runtime = loader(AnalyzerAssetSource { throw IllegalStateException("closed") }).load()
        assertThat(runtime.listingError).contains("closed")
    }

    @Test
    fun emptyFolderLoadsNothing() {
        val result = loader(MapAssetSource(emptyMap())).load()
        assertThat(result.analyzers).isEmpty()
        assertThat(result.rejected).isEmpty()
        assertThat(result.ignored).isEqualTo(0)
    }

    @Test
    fun kotlinAnalyzersBindByIdAndUnnamedOnesAreReported() {
        val source = MapAssetSource.of("cloned-cell.yaml" to CompileFixtures.KOTLIN_CONSISTENCY)
        val result = loader(source).load(
            mapOf("cloned_cell" to ClonedCellTestAnalyzer(), "orphan_analyzer" to OtherTestAnalyzer()),
        )
        assertThat(result.analyzers.single()).isInstanceOf(CompiledKotlin::class.java)
        assertThat(result.unboundKotlin).containsExactly("orphan_analyzer")
    }

    @Test
    fun aKotlinDescriptorWithNoBoundAnalyzerIsNotBuiltNotRejected() {
        val source = MapAssetSource.of(
            "cloned-cell.yaml" to CompileFixtures.KOTLIN_CONSISTENCY,
            "null-cipher.yaml" to CompileFixtures.SIGNATURE,
        )
        val result = loader(source).load(emptyMap())
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher")
        assertThat(result.notBuilt).containsExactly("cloned_cell")
        // Before, the missing class was a load error that only the log showed.
        assertThat(result.rejected).isEmpty()
    }

    @Test
    fun brokenKotlinBindingRejectsTheFileAndOthersStillLoad() {
        // The bound Kotlin analyzer throws when it gives its descriptor. Only its file is rejected.
        val source = MapAssetSource.of(
            "cloned-cell.yaml" to CompileFixtures.KOTLIN_CONSISTENCY,
            "null-cipher.yaml" to CompileFixtures.SIGNATURE,
        )
        val broken = ClonedCellTestAnalyzer(failure = IllegalStateException("boom"))
        val result = loader(source).load(mapOf("cloned_cell" to broken))
        assertThat(result.analyzers.map { it.id }).containsExactly("null_cipher")
        assertThat(result.rejected.single().messages.single()).contains("boom")
    }

    @Test
    fun loaderRejectsBadLimits() {
        val source = MapAssetSource(emptyMap())
        assertThrows(IllegalArgumentException::class.java) { DescriptorLoader(source, compiler, maxFileBytes = 0) }
        assertThrows(IllegalArgumentException::class.java) { DescriptorLoader(source, compiler, maxFiles = 0) }
    }

    @Test
    fun classPathSourceGlobsEveryRootAndNeverReadsTheConfigFolder() {
        val dirRoot = temp.newFolder("module-a")
        File(dirRoot, "assets/analyzers").mkdirs()
        File(dirRoot, "assets/analyzers/null-cipher.yaml").writeText(CompileFixtures.SIGNATURE)
        File(dirRoot, "assets/analyzers/nested").mkdirs()
        File(dirRoot, "assets/analyzers/nested/inner.yaml").writeText(CompileFixtures.RATE)
        File(dirRoot, "assets/analyzer-config").mkdirs()
        File(dirRoot, "assets/analyzer-config/correlation.yaml").writeText("kind: correlation_config\n")

        val jar = File(temp.root, "module-b.jar")
        JarOutputStream(FileOutputStream(jar)).use { out ->
            out.putNextEntry(JarEntry("assets/analyzers/"))
            out.closeEntry()
            out.putNextEntry(JarEntry("assets/analyzers/rate-analyzer.yaml"))
            out.write(CompileFixtures.RATE.toByteArray())
            out.closeEntry()
            out.putNextEntry(JarEntry("assets/analyzers/deeper/skip.yaml"))
            out.write(CompileFixtures.TIMERS.toByteArray())
            out.closeEntry()
            out.putNextEntry(JarEntry("assets/analyzer-config/baseline.yaml"))
            out.write("kind: baseline_config\n".toByteArray())
            out.closeEntry()
        }

        URLClassLoader(arrayOf(dirRoot.toURI().toURL(), jar.toURI().toURL()), null).use { classLoader ->
            val source = ClassPathAnalyzerSource(classLoader)
            val listing = source.list()
            assertThat(listing.unreadableRoots).isEmpty()
            val listed = listing.assets.map { it.fileName }
            assertThat(listed).containsExactly("null-cipher.yaml", "nested", "rate-analyzer.yaml")
            assertThat(listed.none { it.contains("correlation") || it.contains("baseline") }).isTrue()

            val result = loader(source).load()
            assertThat(result.analyzers.map { it.id }).containsExactly("identity_exposure_rate", "null_cipher").inOrder()
            assertThat(result.rejected).isEmpty()
            // The folder "nested" does not match the glob.
            assertThat(result.ignored).isEqualTo(1)
        }
    }
}
