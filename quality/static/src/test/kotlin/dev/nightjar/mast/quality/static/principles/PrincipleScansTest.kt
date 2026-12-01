package dev.nightjar.mast.quality.static.principles

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.quality.static.structure.FileTree
import dev.nightjar.mast.quality.static.structure.MapTree
import dev.nightjar.mast.quality.static.structure.Repository
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant

class PrincipleScansTest {

    private val tree by lazy { FileTree(Repository.root()) }
    private val declarations by lazy { KotlinTypes.declarations(tree, KotlinTypes::isMainSource) }

    // The real tree.

    @Test
    fun `plug-ins join only through multibindings and no file lists them`() {
        val types = PluginTypes.typeNames(declarations)
        assertWithMessage("The plug-in closure found only the root, so the scan would pass on nothing")
            .that(types).containsAtLeast("Analyzer", "ActionPlugin", "Trigger", "OemExtension", "UiContribution")
        val findings = MicrokernelScan.bindingFindings(tree, types) +
            MicrokernelScan.classLiteralFindings(tree, PluginTypes.implementations(declarations))
        assertWithMessage("Plug-ins outside the multibinding rule:\n" + findings.joinToString("\n"))
            .that(findings).isEmpty()
    }

    @Test
    fun `core and backend code holds no EFS path, QRTR table or operator table`() {
        assertThat(tree.paths.any { DataOverCodeScan.inScope(it) }).isTrue()
        val findings = DataOverCodeScan.findings(tree)
        assertWithMessage("Device data in code:\n" + findings.joinToString("\n")).that(findings).isEmpty()
    }

    @Test
    fun `detection and policy name no backend, OEM or bridge type`() {
        assertThat(tree.paths.any { EventModelScan.inScope(it) }).isTrue()
        val findings = EventModelScan.findings(tree)
        assertWithMessage("Vendor types in detection or policy:\n" + findings.joinToString("\n"))
            .that(findings).isEmpty()
    }

    @Test
    fun `only the bridge launcher runs su and the manifests request only allowed permissions`() {
        assertThat(tree.exists(LeastPrivilegeScan.LAUNCHER_PATH)).isTrue()
        val findings = LeastPrivilegeScan.suFindings(tree) +
            LeastPrivilegeScan.permissionFindings(
                LeastPrivilegeScan.requestedPermissions(tree),
                LeastPrivilegeScan.loadAllowList(),
            )
        assertWithMessage("Least-privilege problems:\n" + findings.joinToString("\n")).that(findings).isEmpty()
    }

    @Test
    fun `the domain enums have one definition`() {
        val result = DomainEnumScan.check(tree, KNOWN_DOMAIN_DUPLICATES)
        assertWithMessage("Second definitions:\n" + result.findings.joinToString("\n")).that(result.findings).isEmpty()
        assertWithMessage("Remove these entries from KNOWN_DOMAIN_DUPLICATES").that(result.staleExceptions).isEmpty()
    }

    @Test
    fun `the write-gate suite ran green in the last nightly run`() {
        val dir = System.getenv(NightlySuites.RESULTS_ENV)
        // Only the nightly job has these reports. Without them the check cannot decide, so it is
        // reported as skipped, never as passed.
        assumeTrue("${NightlySuites.RESULTS_ENV} is not set: no nightly results to check", !dir.isNullOrBlank())
        val folder = File(dir!!)
        assertWithMessage("${NightlySuites.RESULTS_ENV} is not a folder: $dir").that(folder.isDirectory).isTrue()
        val (cases, unreadable) = NightlySuites.readReports(folder)
        assertWithMessage("Unreadable reports").that(unreadable).isEmpty()
        val problems = NightlySuites.problems(cases, Instant.now())
        assertWithMessage("Nightly suite problems:\n" + problems.joinToString("\n")).that(problems).isEmpty()
    }

    // Seeded microkernel violations.

    private val pluginApi = mapOf(
        "dal/api/src/main/kotlin/dev/nightjar/mast/dal/api/plugin/Plugin.kt" to "public interface Plugin {\n}\n",
        "core/api/src/main/kotlin/dev/nightjar/mast/core/api/analyzer/Analyzer.kt" to
            "public interface Analyzer : Plugin {\n}\n",
        "core/detection/src/main/kotlin/x/BaseAnalyzer.kt" to "abstract class BaseAnalyzer : Analyzer\n",
        "core/detection/src/main/kotlin/x/A.kt" to
            "class FirstAnalyzer : BaseAnalyzer()\nclass SecondAnalyzer(val x: Int) : BaseAnalyzer(), Runnable {\n}\n",
    )

    private fun pluginTree(vararg extra: Pair<String, String>) = MapTree(pluginApi + extra.toMap())

    @Test
    fun `the plug-in closure follows interfaces and abstract base classes`() {
        val decls = KotlinTypes.declarations(pluginTree(), KotlinTypes::isMainSource)
        assertThat(PluginTypes.typeNames(decls))
            .containsExactly("Plugin", "Analyzer", "BaseAnalyzer", "FirstAnalyzer", "SecondAnalyzer")
        assertThat(PluginTypes.implementations(decls)).containsExactly("FirstAnalyzer", "SecondAnalyzer")
    }

    @Test
    fun `a binding of a plug-in type without a multibinding fails`() {
        val module = """
            @Module
            @InstallIn(SingletonComponent::class)
            abstract class DetectionModule {
                @Binds
                abstract fun first(analyzer: FirstAnalyzer): Analyzer

                @Binds @IntoSet
                abstract fun second(analyzer: SecondAnalyzer): Analyzer

                @Provides @IntoMap @StringKey("x")
                fun keyed(): dev.nightjar.mast.core.api.analyzer.Analyzer = FirstAnalyzer()

                @BindsOptionalOf
                abstract fun optional(): Analyzer

                @Provides
                fun other(): Clock = Clock()

                @Provides
                fun concrete(): FirstAnalyzer = FirstAnalyzer()
            }
        """.trimIndent()
        val tree = pluginTree("core/detection/src/main/kotlin/x/DetectionModule.kt" to module)
        val types = PluginTypes.typeNames(KotlinTypes.declarations(tree, KotlinTypes::isMainSource))
        val findings = MicrokernelScan.bindingFindings(tree, types)
        assertThat(findings.map { it.path }).containsExactly("core/detection/src/main/kotlin/x/DetectionModule.kt:4")
        assertThat(findings.single().message).contains("first binds the plug-in type Analyzer")
    }

    @Test
    fun `a file outside the app that lists two plug-ins by class literal fails`() {
        val registry = "val all = listOf(FirstAnalyzer::class, SecondAnalyzer::class, Analyzer::class)\n"
        val decls = KotlinTypes.declarations(pluginTree(), KotlinTypes::isMainSource)
        val impls = PluginTypes.implementations(decls)
        val outside = MapTree(mapOf("core/detection/src/main/kotlin/x/Registry.kt" to registry))
        val inApp = MapTree(mapOf("app/src/main/kotlin/x/Registry.kt" to registry))
        val inTest = MapTree(mapOf("core/detection/src/test/kotlin/x/Registry.kt" to registry))
        val one = MapTree(mapOf("core/detection/src/main/kotlin/x/One.kt" to "val a = FirstAnalyzer::class\n"))
        assertThat(MicrokernelScan.classLiteralFindings(outside, impls).single().message).contains("2 plug-in classes")
        assertThat(MicrokernelScan.classLiteralFindings(inApp, impls)).isEmpty()
        assertThat(MicrokernelScan.classLiteralFindings(inTest, impls)).isEmpty()
        assertThat(MicrokernelScan.classLiteralFindings(one, impls)).isEmpty()
    }

    // Seeded data-over-code violations.

    @Test
    fun `an EFS path literal in core or backend code fails, but not in a comment, test or profile`() {
        val code = "// see /nv/item_files/modem/x\nval path = \"/nv/item_files/modem/lte/x\"\n"
        assertThat(DataOverCodeScan.scan("backend/qualcomm/src/main/kotlin/A.kt", code).map { it.path })
            .containsExactly("backend/qualcomm/src/main/kotlin/A.kt:2")
        val tree = MapTree(
            mapOf(
                "backend/qualcomm/src/test/kotlin/A.kt" to code,
                "profiles/src/main/kotlin/A.kt" to code,
                "core/policy/src/main/kotlin/A.kt" to "// /nv/item_files/x\n",
            ),
        )
        assertThat(DataOverCodeScan.findings(tree)).isEmpty()
    }

    @Test
    fun `an operator table fails, the test PLMN does not`() {
        // Invented PLMNs in the operator range (first digit 2 to 7) that no public network uses.
        val strings = "val t = setOf(\"29945\", \"299-10\", \"799260\")\n"
        val pairs = "val t = listOf(Plmn(299, 45), Plmn(299, 10), Plmn(799, 260))\n"
        val test = "val t = setOf(\"00101\", \"001-01\", \"001001\", \"29945\")\n"
        val path = "core/policy/src/main/kotlin/A.kt"
        assertThat(DataOverCodeScan.scan(path, strings).single().message).contains("MCC/MNC")
        assertThat(DataOverCodeScan.scan(path, pairs).single().message).contains("number pairs")
        assertThat(DataOverCodeScan.scan(path, test)).isEmpty()
    }

    @Test
    fun `a QRTR service table fails, a table in a file without QRTR does not`() {
        val map = "// QRTR services\nval services = mapOf(\"nas\" to 3, \"wds\" to 1, \"dms\" to 2)\n"
        val enum = "/* qrtr */\nenum class Service(val id: Int) {\n    NAS(3),\n    WDS(1),\n    DMS(2),\n}\n" +
            "val q = \"qrtr\"\n"
        val noQrtr = "val levels = mapOf(\"a\" to 3, \"b\" to 1, \"c\" to 2)\n"
        val path = "backend/a/src/main/kotlin/A.kt"
        // Comments are removed before the scan, so the QRTR mention must be in code.
        assertThat(DataOverCodeScan.scan(path, "val q = \"qrtr\"\n$map")).hasSize(1)
        assertThat(DataOverCodeScan.scan(path, enum).single().message).contains("enum entries")
        assertThat(DataOverCodeScan.scan(path, noQrtr)).isEmpty()
    }

    // Seeded event-model violations.

    @Test
    fun `a backend, OEM or bridge type in detection or policy fails`() {
        val code = "import dev.nightjar.mast.backend.qualcomm.F3Frame\nval x = dev.nightjar.mast.oem.oplus.Hint()\n" +
            "import dev.nightjar.mast.bridge.launcher.BridgeLauncher\nimport dev.nightjar.mast.core.api.event.Event\n"
        val tree = MapTree(
            mapOf(
                "core/detection/src/main/kotlin/x/A.kt" to code,
                "core/policy/src/main/kotlin/x/B.kt" to code,
                "core/enforcement/src/main/kotlin/x/C.kt" to code,
                "core/policy/src/test/kotlin/x/D.kt" to code,
            ),
        )
        val findings = EventModelScan.findings(tree)
        assertThat(findings.map { it.path }).containsExactly(
            "core/detection/src/main/kotlin/x/A.kt:1",
            "core/detection/src/main/kotlin/x/A.kt:2",
            "core/detection/src/main/kotlin/x/A.kt:3",
            "core/policy/src/main/kotlin/x/B.kt:1",
            "core/policy/src/main/kotlin/x/B.kt:2",
            "core/policy/src/main/kotlin/x/B.kt:3",
        )
    }

    // Seeded least-privilege violations.

    @Test
    fun `su outside the bridge launcher fails`() {
        val code = "val a = \"su\"\nval b = listOf(\"/system/xbin/su\", \"-c\")\nval c = \"su -c id\"\n" +
            "val d = \"su granted\"\n// \"su\"\n"
        val tree = MapTree(
            mapOf(
                "dal/registry/src/main/kotlin/x/A.kt" to code,
                LeastPrivilegeScan.LAUNCHER_PATH to code,
                "dal/registry/src/test/kotlin/x/A.kt" to code,
                "quality/tests/src/main/kotlin/x/LabShell.kt" to code,
            ),
        )
        assertThat(LeastPrivilegeScan.suFindings(tree).map { it.path }).containsExactly(
            "dal/registry/src/main/kotlin/x/A.kt:1",
            "dal/registry/src/main/kotlin/x/A.kt:2",
            "dal/registry/src/main/kotlin/x/A.kt:3",
        )
    }

    @Test
    fun `su command detection`() {
        for (yes in listOf("su", " su ", "/system/bin/su", "su -c ls", "su 0 sh", "su root", "su --mount-master")) {
            assertWithMessage(yes).that(LeastPrivilegeScan.isSuCommand(yes)).isTrue()
        }
        for (no in listOf("su granted", "sum", "issue", "su: not found", "/su/x", "")) {
            assertWithMessage(no).that(LeastPrivilegeScan.isSuCommand(no)).isFalse()
        }
    }

    @Test
    fun `a permission outside the allow-list fails, and an unused allow-list line too`() {
        val manifest = """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                xmlns:tools="http://schemas.android.com/tools">
                <uses-permission android:name="android.permission.INTERNET" />
                <uses-permission
                    android:name="android.permission.READ_PHONE_NUMBERS" />
                <uses-permission-sdk-23 android:name="android.permission.CAMERA"/>
                <uses-permission android:name="android.permission.WAKE_LOCK" tools:node="remove" />
                <!-- <uses-permission android:name="android.permission.READ_SMS" /> -->
            </manifest>
        """.trimIndent()
        val tree = MapTree(
            mapOf(
                "app/src/main/AndroidManifest.xml" to manifest,
                "app/src/androidTest/AndroidManifest.xml" to manifest.replace("CAMERA", "RECORD_AUDIO"),
            ),
        )
        val requested = LeastPrivilegeScan.requestedPermissions(tree)
        assertThat(requested.keys).containsExactly("app/src/main/AndroidManifest.xml")
        assertThat(requested.values.single()).containsExactly(
            "android.permission.INTERNET",
            "android.permission.READ_PHONE_NUMBERS",
            "android.permission.CAMERA",
        )
        val allowed = LeastPrivilegeScan.parseAllowList(
            "# comment\nandroid.permission.INTERNET\n\nandroid.permission.VIBRATE # old\n",
        )
        val messages = LeastPrivilegeScan.permissionFindings(requested, allowed).map { it.message }
        assertThat(messages.filter { it.startsWith("requests ") }).hasSize(2)
        assertThat(messages.any { "READ_PHONE_NUMBERS" in it }).isTrue()
        assertThat(messages.any { "allows android.permission.VIBRATE" in it }).isTrue()
    }

    @Test
    fun `the allow-list on the classpath parses`() {
        assertThat(LeastPrivilegeScan.loadAllowList()).contains("android.permission.INTERNET")
    }

    // Seeded domain enum violations.

    private val apiModel = "core/api/src/main/kotlin/dev/nightjar/mast/core/api/model"
    private val owners = mapOf(
        "$apiModel/policy/Level.kt" to "enum class Level { A }\n",
        "$apiModel/detection/Verdict.kt" to "enum class Verdict { A }\n",
    )

    @Test
    fun `a second definition of a domain enum fails`() {
        val tree = MapTree(
            owners + mapOf(
                "core/policy/src/main/kotlin/x/Mine.kt" to "sealed interface Verdict\n",
                "ui/x/src/main/kotlin/x/Alias.kt" to "typealias Level = Int\n",
                "core/policy/src/test/kotlin/x/T.kt" to "enum class Verdict { B }\n",
                "core/policy/src/main/kotlin/x/Use.kt" to
                    "val v = Verdict.A\nval c = Verdict::class\nclass LevelMeter\n",
            ),
        )
        val findings = DomainEnumScan.check(tree).findings
        assertThat(findings.map { it.path })
            .containsExactly("core/policy/src/main/kotlin/x/Mine.kt:1", "ui/x/src/main/kotlin/x/Alias.kt:1")
        assertThat(DomainEnumScan.check(MapTree(owners)).findings).isEmpty()
    }

    @Test
    fun `a missing owner definition fails, a known duplicate is skipped and a stale one reported`() {
        val missing = DomainEnumScan.check(MapTree(owners.filterKeys { !it.endsWith("Level.kt") }))
        assertThat(missing.findings.single().message).contains("no definition of Level")
        val dup = "hook/src/main/kotlin/x/H.kt"
        val tree = MapTree(owners + (dup to "enum class Verdict { B }\n"))
        val known = setOf(dup to "Verdict", "gone/src/main/kotlin/G.kt" to "Level")
        val result = DomainEnumScan.check(tree, known)
        assertThat(result.findings).isEmpty()
        assertThat(result.staleExceptions).containsExactly("gone/src/main/kotlin/G.kt Level")
    }

    // Seeded nightly results.

    private val now = Instant.parse("2026-11-23T06:00:00Z")

    private fun report(className: String, timestamp: String, body: String = "") = """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuite name="$className" tests="1" timestamp="$timestamp">
          <testcase name="run" classname="$className">$body</testcase>
        </testsuite>
    """.trimIndent().toByteArray()

    private fun cases(vararg reports: ByteArray) = reports.flatMap { NightlySuites.parse(it).orEmpty() }

    @Test
    fun `the suite green and recent passes`() {
        val green = cases(
            report("dev.nightjar.mast.quality.tests.writegate.WriteGateConformanceTest", "2026-11-23T01:30:00"),
        )
        assertThat(NightlySuites.problems(green, now)).isEmpty()
    }

    @Test
    fun `a failed, missing, skipped, old or undated suite fails`() {
        val write = "dev.nightjar.mast.quality.tests.writegate.WriteGateConformanceTest"
        val failed = cases(report(write, "2026-11-23T01:00:00", "<failure message=\"x\"/>"))
        assertThat(NightlySuites.problems(failed, now).single()).contains("write gate: 1 test(s) failed")
        val skipped = cases(report(write, "2026-11-23T01:00:00", "<skipped/>"))
        assertThat(NightlySuites.problems(skipped, now).single()).contains("no test ran")
        val old = cases(report(write, "2026-11-21T01:00:00"))
        assertThat(NightlySuites.problems(old, now).single()).contains("older than 36 h")
        val undated = cases(report(write, ""))
        assertThat(NightlySuites.problems(undated, now).single()).contains("not known")
        val missing = cases(report("dev.nightjar.mast.quality.tests.other.SomeTest", "2026-11-23T01:00:00"))
        assertThat(NightlySuites.problems(missing, now).single()).contains("no test of the suite")
        assertThat(NightlySuites.problems(emptyList(), now)).hasSize(1)
    }

    @Test
    fun `report parsing refuses bad XML and doctype declarations`() {
        assertThat(NightlySuites.parse("<testsuite".toByteArray())).isNull()
        val doctype = "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY e \"y\">]><testsuite>&e;</testsuite>"
        assertThat(NightlySuites.parse(doctype.toByteArray())).isNull()
        assertThat(NightlySuites.parseTime("2026-11-23T01:00:00+05:30"))
            .isEqualTo(Instant.parse("2026-11-22T19:30:00Z"))
        assertThat(NightlySuites.parseTime("yesterday")).isNull()
    }
}
