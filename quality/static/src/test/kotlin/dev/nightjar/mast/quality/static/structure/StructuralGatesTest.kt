package dev.nightjar.mast.quality.static.structure

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.quality.catalog.CatalogConformance
import org.junit.Test

class StructuralGatesTest {

    private val tree by lazy { FileTree(Repository.root()) }
    private val catalog by lazy { CatalogConformance.fromCatalog() }

    // The real tree.

    @Test
    fun `the walk of the real tree is complete`() {
        assertThat(tree.paths).isNotEmpty()
        assertWithMessage("The tree walk stopped early").that(tree.truncated).isFalse()
    }

    @Test
    fun `every analyzer descriptor has a positive and a negative fixture`() {
        assertWithMessage("The real tree has no analyzer descriptor, so the gate would pass on nothing")
            .that(AnalyzerFixtureGate.descriptors(tree)).isNotEmpty()
        val result = AnalyzerFixtureGate.check(tree, KNOWN_FIXTURE_GAPS)
        assertWithMessage("Descriptors without fixtures:\n" + result.findings.joinToString("\n"))
            .that(result.findings).isEmpty()
        assertWithMessage("Remove these entries from KNOWN_FIXTURE_GAPS (they have fixtures or no descriptor)")
            .that(result.staleGaps).isEmpty()
    }

    @Test
    fun `the journal core has a recovery test`() {
        val findings = JournalRecoveryGate.check(tree)
        assertWithMessage("Journal core without a recovery test:\n" + findings.joinToString("\n"))
            .that(findings).isEmpty()
    }

    @Test
    fun `every backend decoder has a golden-frame fixture`() {
        val findings = DecoderGoldenGate.check(tree)
        assertWithMessage("Decoders without a golden-frame fixture:\n" + findings.joinToString("\n"))
            .that(findings).isEmpty()
    }

    @Test
    fun `every descriptor names catalog capabilities and resolvable string keys`() {
        assertThat(DescriptorReferenceGate.descriptorPaths(tree)).isNotEmpty()
        val findings = DescriptorReferenceGate.check(tree, catalog)
        assertWithMessage("Descriptor reference problems:\n" + findings.joinToString("\n"))
            .that(findings).isEmpty()
    }

    // Seeded analyzer fixture violations.

    private val descriptor = "core/detection/src/main/assets/analyzers/seed-detector.yaml"
    private val testDir = "core/detection/src/test/resources/dev/nightjar/mast/detection/seed_detector"

    private fun seededTree(vararg extra: Pair<String, String>): MapTree =
        MapTree(mapOf(descriptor to "id: seed_detector\n") + extra.toMap())

    private val positive = "findings:\n  - analyzer: seed_detector\n    version: 1\n    reason: r\n" +
        "    severity: LOW\n    evidence_seqs: [1]\n"

    @Test
    fun `a descriptor without fixtures fails and the message names the files`() {
        val result = AnalyzerFixtureGate.check(seededTree())
        assertThat(result.findings).hasSize(1)
        val finding = result.findings.single()
        assertThat(finding.path).isEqualTo(descriptor)
        assertThat(finding.message).contains("positive and negative")
        assertThat(finding.message).contains("core/detection/src/test/")
        assertThat(finding.message).contains("seed_detector/<name>.events.jsonl")
    }

    @Test
    fun `a descriptor with only a positive fixture fails for the negative one`() {
        val result = AnalyzerFixtureGate.check(
            seededTree("$testDir/hit.events.jsonl" to "{}\n", "$testDir/hit.expected.yaml" to positive),
        )
        assertThat(result.findings.single().message).contains("no negative analyzer fixture")
    }

    @Test
    fun `a descriptor with a positive and a negative fixture passes`() {
        val result = AnalyzerFixtureGate.check(
            seededTree(
                "$testDir/hit.events.jsonl" to "{}\n",
                "$testDir/hit.expected.yaml" to positive,
                "$testDir/quiet/calm.events.jsonl" to "{}\n",
                "$testDir/quiet/calm.expected.yaml" to "findings: []\n",
            ),
        )
        assertThat(result.findings).isEmpty()
    }

    @Test
    fun `fixtures in another detector folder or another module do not count`() {
        val result = AnalyzerFixtureGate.check(
            seededTree(
                "core/detection/src/test/resources/other_detector/hit.events.jsonl" to "{}\n",
                "core/detection/src/test/resources/other_detector/hit.expected.yaml" to positive,
                "replay/src/test/resources/seed_detector/calm.events.jsonl" to "{}\n",
                "replay/src/test/resources/seed_detector/calm.expected.yaml" to "findings: []\n",
            ),
        )
        assertThat(result.findings.single().message).contains("positive and negative")
    }

    @Test
    fun `an expected file without events or with bad YAML is a finding`() {
        val result = AnalyzerFixtureGate.check(
            seededTree(
                "$testDir/lonely.expected.yaml" to positive,
                "$testDir/bad.events.jsonl" to "{}\n",
                "$testDir/bad.expected.yaml" to "findings: {not: a list}\n",
            ),
        )
        val messages = result.findings.map { it.toString() }
        assertThat(
            messages.any { "lonely.expected.yaml: has no events file" in it && "lonely.events.jsonl" in it },
        ).isTrue()
        assertThat(messages.any { "bad.expected.yaml: cannot be read" in it }).isTrue()
        assertThat(messages.any { it.startsWith(descriptor) }).isTrue()
    }

    @Test
    fun `a known gap is skipped, and a stale known gap is reported`() {
        val skipped = AnalyzerFixtureGate.check(seededTree(), setOf("seed-detector"))
        assertThat(skipped.findings).isEmpty()
        assertThat(skipped.staleGaps).isEmpty()

        val stale = AnalyzerFixtureGate.check(
            seededTree(
                "$testDir/hit.events.jsonl" to "{}\n",
                "$testDir/hit.expected.yaml" to positive,
                "$testDir/calm.events.jsonl" to "{}\n",
                "$testDir/calm.expected.yaml" to "findings: []\n",
            ),
            setOf("seed-detector", "gone-detector"),
        )
        assertThat(stale.staleGaps).containsExactly("gone-detector", "seed-detector").inOrder()
    }

    @Test
    fun `classify reads the findings list`() {
        assertThat(AnalyzerFixtureGate.classify(positive)).isEqualTo(AnalyzerFixtureGate.FixtureKind.POSITIVE)
        assertThat(AnalyzerFixtureGate.classify("findings: []\n")).isEqualTo(AnalyzerFixtureGate.FixtureKind.NEGATIVE)
        assertThat(AnalyzerFixtureGate.classify(null)).isNull()
        assertThat(AnalyzerFixtureGate.classify("")).isNull()
        assertThat(AnalyzerFixtureGate.classify("other: []\n")).isNull()
        assertThat(AnalyzerFixtureGate.classify("findings: [")).isNull()
        assertThat(AnalyzerFixtureGate.classify("- a\n")).isNull()
    }

    @Test
    fun `a descriptor in a debug-only module needs no fixtures, one in a shipped module does`() {
        val build = "dependencies {\n    implementation(project(\":core:detection\"))\n" +
            "    debugImplementation(project(\":quality\"))\n}\n"
        val tree = MapTree(
            mapOf(
                AnalyzerFixtureGate.APP_BUILD to build,
                "quality/src/main/assets/analyzers/busy.yaml" to "id: busy\n",
                "core/detection/src/main/assets/analyzers/shipped.yaml" to "id: shipped\n",
            ),
        )
        assertThat(AnalyzerFixtureGate.debugOnlyModules(tree)).containsExactly("quality")
        assertThat(AnalyzerFixtureGate.check(tree).findings.map { it.path })
            .containsExactly("core/detection/src/main/assets/analyzers/shipped.yaml")
    }

    // Seeded journal recovery violations.

    private val actionPath =
        "core/enforcement/src/main/kotlin/dev/nightjar/mast/enforcement/actions/block_2g/Block2gAction.kt"
    private val actionCode = """
        package dev.nightjar.mast.enforcement.actions.block_2g

        import dev.nightjar.mast.core.api.action.ActionPlugin

        class Block2gAction @Inject constructor(
            private val bridge: Bridge,
            private val onDone: (Int) -> Unit,
        ) : ActionPlugin {
            override fun id() = "block_2g"
        }
    """.trimIndent()

    private val resolverPath =
        "core/enforcement/src/main/kotlin/dev/nightjar/mast/enforcement/journal/JournalStartupResolver.kt"
    private val resolverCode = "class JournalStartupResolver {\n}\n"

    @Test
    fun `the journal core without a recovery test fails and names the test file`() {
        val findings = JournalRecoveryGate.check(MapTree(mapOf(resolverPath to resolverCode)))
        assertThat(findings).hasSize(1)
        assertThat(findings.single().path).isEqualTo(resolverPath)
        assertThat(findings.single().message).contains(
            "core/enforcement/src/test/kotlin/dev/nightjar/mast/enforcement/journal/JournalStartupResolverTest.kt",
        )
    }

    @Test
    fun `the journal core with its recovery test passes, and actions need no test of their own`() {
        val testPath = "core/enforcement/src/test/kotlin/dev/nightjar/mast/enforcement/journal/JournalStartupResolverTest.kt"
        val tree = MapTree(
            mapOf(
                resolverPath to resolverCode,
                testPath to "class JournalStartupResolverTest {\n}\n",
                actionPath to actionCode,
            ),
        )
        assertThat(JournalRecoveryGate.check(tree)).isEmpty()
    }

    @Test
    fun `a test that does not declare the class, a test in another module or a missing core class fails`() {
        val empty = "core/enforcement/src/test/kotlin/x/JournalStartupResolverTest.kt" to
            "// class JournalStartupResolverTest\n"
        val elsewhere = "app/src/test/kotlin/x/JournalStartupResolverTest.kt" to "class JournalStartupResolverTest\n"
        assertThat(JournalRecoveryGate.check(MapTree(mapOf(resolverPath to resolverCode, empty)))).hasSize(1)
        assertThat(JournalRecoveryGate.check(MapTree(mapOf(resolverPath to resolverCode, elsewhere)))).hasSize(1)
        val gone = JournalRecoveryGate.check(MapTree(mapOf(actionPath to actionCode)))
        assertThat(gone.single().message).contains("has no journal core class JournalStartupResolver")
    }

    @Test
    fun `abstract actions, interfaces, comments, constructor parameters and the API module are skipped`() {
        val code = """
            abstract class BaseAction : ActionPlugin
            interface Marker : ActionPlugin
            // class Commented : ActionPlugin
            class Wrapper(private val delegate: ActionPlugin) : Runnable {
                override fun run() = Unit
            }
        """.trimIndent()
        val tree = MapTree(
            mapOf(
                "core/enforcement/src/main/kotlin/x/Base.kt" to code,
                "core/api/src/main/kotlin/dev/nightjar/mast/core/api/action/Impl.kt" to "class Impl : ActionPlugin\n",
                "core/enforcement/src/test/kotlin/x/TestAction.kt" to "class TestAction : ActionPlugin\n",
            ),
        )
        assertThat(JournalRecoveryGate.actionClasses(tree)).isEmpty()
    }

    @Test
    fun `objects, qualified supertypes and several supertypes are found`() {
        val code = """
            object NoRoaming : dev.nightjar.mast.core.api.action.ActionPlugin
            class Two(val a: Int) : Base(a), ActionPlugin {
            }
        """.trimIndent()
        val tree = MapTree(mapOf("oem/oplus/src/main/kotlin/x/A.kt" to code))
        val names = JournalRecoveryGate.actionClasses(tree).map { it.name }
        assertThat(names).containsExactly("NoRoaming", "Two")
    }

    // Seeded decoder violations.

    private val decoderPath =
        "backend/qualcomm/src/main/kotlin/dev/nightjar/mast/backend/qualcomm/decoder/F3FrameDecoder.kt"
    private val decoderCode = "class F3FrameDecoder {\n    fun decode() = Unit\n}\n"

    @Test
    fun `a decoder without a golden-frame fixture fails and names the files`() {
        val findings = DecoderGoldenGate.check(MapTree(mapOf(decoderPath to decoderCode)))
        assertThat(findings).hasSize(1)
        assertThat(findings.single().message).contains("backend/qualcomm/src/test/resources/")
        assertThat(findings.single().message).contains("f3_frame_<case>.frames.bin")
        assertThat(findings.single().message).contains("f3_frame_<case>.events.jsonl")
    }

    @Test
    fun `a matching frames and events pair passes, by file name or folder name`() {
        val res = "backend/qualcomm/src/test/resources/golden"
        val byName = MapTree(
            mapOf(
                decoderPath to decoderCode,
                "$res/f3_frame_attach.frames.bin" to "",
                "$res/f3_frame_attach.events.jsonl" to "",
            ),
        )
        val byFolder = MapTree(
            mapOf(
                decoderPath to decoderCode,
                "$res/f3-frame/attach.frames.bin" to "",
                "$res/f3-frame/attach.events.jsonl" to "",
            ),
        )
        assertThat(DecoderGoldenGate.check(byName)).isEmpty()
        assertThat(DecoderGoldenGate.check(byFolder)).isEmpty()
    }

    @Test
    fun `half a pair, another decoder's fixture or another module's fixture does not count`() {
        val res = "backend/qualcomm/src/test/resources/golden"
        val half = MapTree(mapOf(decoderPath to decoderCode, "$res/f3_frame_attach.frames.bin" to ""))
        val other = MapTree(
            mapOf(decoderPath to decoderCode, "$res/qmi_attach.frames.bin" to "", "$res/qmi_attach.events.jsonl" to ""),
        )
        val module = MapTree(
            mapOf(
                decoderPath to decoderCode,
                "backend/aosp/src/test/resources/f3_frame.frames.bin" to "",
                "backend/aosp/src/test/resources/f3_frame.events.jsonl" to "",
            ),
        )
        assertThat(DecoderGoldenGate.check(half)).hasSize(1)
        assertThat(DecoderGoldenGate.check(other)).hasSize(1)
        assertThat(DecoderGoldenGate.check(module)).hasSize(1)
    }

    @Test
    fun `only concrete Decoder classes under a decoder folder of a backend count`() {
        val tree = MapTree(
            mapOf(
                "backend/qualcomm/src/main/kotlin/x/decoder/Parts.kt" to
                    "interface FrameDecoder\nabstract class BaseDecoder\nclass Helper\ndata class Frame(val a: Int)\n",
                "backend/qualcomm/src/main/kotlin/x/other/LoneDecoder.kt" to "class LoneDecoder\n",
                "core/detection/src/main/kotlin/x/decoder/CoreDecoder.kt" to "class CoreDecoder\n",
            ),
        )
        assertThat(DecoderGoldenGate.decoderClasses(tree)).isEmpty()
    }

    // Seeded descriptor reference violations.

    private val stringsPath = "core/detection/src/main/res/values/strings_seed_detector.xml"
    private val strings = """
        <resources>
            <string name="seed_title">Title</string>
            <plurals name="seed_count"><item quantity="other">%d</item></plurals>
            <!-- <string name="seed_commented">x</string> -->
        </resources>
    """.trimIndent()

    @Test
    fun `an unknown string key fails and names the strings file`() {
        val yaml = "id: seed_detector\nstrings:\n  title: \"@string/seed_title\"\n" +
            "  summary: \"@string/seed_missing\"\n" +
            "  count: \"@string/seed_count\"\n  gone: \"@string/seed_commented\"\n"
        val tree = MapTree(mapOf(descriptor to yaml, stringsPath to strings))
        val findings = DescriptorReferenceGate.check(tree, catalog)
        assertThat(findings.map { it.path }).containsExactly("$descriptor:4", "$descriptor:6")
        assertThat(findings.first().message).contains("core/detection/src/main/res/values/")
    }

    @Test
    fun `a string key in a YAML comment is not checked, but one in quotes with a hash is`() {
        val yaml = "id: seed_detector\n# old: \"@string/seed_old\"\ntitle: \"@string/seed_title\" # @string/seed_x\n" +
            "summary: \"#1 @string/seed_quoted\"\n"
        val tree = MapTree(mapOf(descriptor to yaml, stringsPath to strings))
        val findings = DescriptorReferenceGate.check(tree, catalog)
        assertThat(findings.map { it.path }).containsExactly("$descriptor:4")
    }

    @Test
    fun `strings of another module or another language do not resolve a key`() {
        val yaml = "id: seed_detector\ntitle: \"@string/seed_title\"\n"
        val elsewhere = MapTree(mapOf(descriptor to yaml, "core/alerts/src/main/res/values/strings.xml" to strings))
        val hindiOnly =
            MapTree(mapOf(descriptor to yaml, "core/detection/src/main/res/values-hi/strings.xml" to strings))
        assertThat(DescriptorReferenceGate.check(elsewhere, catalog)).hasSize(1)
        assertThat(DescriptorReferenceGate.check(hindiOnly, catalog)).hasSize(1)
    }

    @Test
    fun `an unknown capability in an analyzer or feature descriptor fails`() {
        val yaml = "id: seed_detector\nrequires:\n  all: [obs.made_up.capability]\n"
        val feature = "core/policy/src/main/assets/features/seed-feature.yaml"
        val findings = DescriptorReferenceGate.check(MapTree(mapOf(descriptor to yaml, feature to yaml)), catalog)
        assertThat(findings.map { it.path }).containsExactly(descriptor, feature)
        assertThat(findings.first().message).contains("obs.made_up.capability")
    }

    @Test
    fun `an unreadable descriptor fails`() {
        val findings = DescriptorReferenceGate.check(MapTree(mapOf(descriptor to "requires: [\n")), catalog)
        assertThat(findings).isNotEmpty()
    }

    @Test
    fun `yaml comments are cut only outside quotes`() {
        assertThat(DescriptorReferenceGate.withoutYamlComment("a: 1 # c")).isEqualTo("a: 1 ")
        assertThat(DescriptorReferenceGate.withoutYamlComment("a: \"x # y\"")).isEqualTo("a: \"x # y\"")
        assertThat(DescriptorReferenceGate.withoutYamlComment("a: 'it''s # y' # z")).isEqualTo("a: 'it''s # y' ")
        assertThat(DescriptorReferenceGate.withoutYamlComment("a: b#c")).isEqualTo("a: b#c")
        assertThat(DescriptorReferenceGate.withoutYamlComment("# all")).isEqualTo("")
    }
}
