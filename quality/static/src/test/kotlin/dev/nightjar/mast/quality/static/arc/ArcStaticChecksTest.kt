package dev.nightjar.mast.quality.static.arc

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.quality.static.structure.FileTree
import dev.nightjar.mast.quality.static.structure.MapTree
import dev.nightjar.mast.quality.static.structure.Repository
import org.junit.Test

class ArcStaticChecksTest {

    private val tree by lazy { FileTree(Repository.root()) }

    // The real tree.

    @Test
    fun `detection runs on a plain JVM for the replay`() {
        val android = ReplayableDetection.androidFindings(tree, DETECTION_ANDROID_ADAPTERS)
        val findings = android.findings + ReplayableDetection.implementationFindings(tree) +
            ReplayableDetection.replayModuleFindings(tree)
        assertWithMessage("Detection code the replay cannot run:\n" + findings.joinToString("\n"))
            .that(findings).isEmpty()
        assertWithMessage("Remove these entries from DETECTION_ANDROID_ADAPTERS").that(android.staleAdapters).isEmpty()
    }

    @Test
    fun `only enforcement and OEM actions call mutating DAL methods`() {
        val methods = MutatingCallScan.mutatingMethods(tree)
        assertWithMessage("No mutating DAL method found, so the scan would pass on nothing")
            .that(methods.map { it.provider }).containsAtLeast("RadioPolicyProvider", "NvStore")
        val findings = MutatingCallScan.findings(tree, methods)
        assertWithMessage("Mutating DAL calls outside the reconciler path:\n" + findings.joinToString("\n"))
            .that(findings).isEmpty()
    }

    @Test
    fun `every screen has a screenshot test`() {
        assertThat(ScreenshotCoverage.screens(tree)).isNotEmpty()
        val result = ScreenshotCoverage.check(tree, KNOWN_SCREENSHOT_GAPS)
        assertWithMessage("Screens without a screenshot test:\n" + result.findings.joinToString("\n"))
            .that(result.findings).isEmpty()
        assertWithMessage("Remove these entries from KNOWN_SCREENSHOT_GAPS").that(result.staleGaps).isEmpty()
    }

    @Test
    fun `every icon name in UI code is in the symbol font`() {
        val names = IconNames.fontNames(tree)
        assertThat(names).contains("shield")
        val findings = IconNames.findings(tree, names)
        assertWithMessage("Icon names that the symbol font does not hold:\n" + findings.joinToString("\n"))
            .that(findings).isEmpty()
    }

    @Test
    fun `an icon name outside the font fails and a font name passes`() {
        val symbols = "ui/design/src/main/kotlin/dev/nightjar/mast/ui/design/icon/NjSymbols.kt"
        val screen = "ui/feature-map/src/main/kotlin/x/MapScreen.kt"
        val tree = MapTree(
            mapOf(
                symbols to "val names: Set<String> = setOf(\"shield\", \"lock\")\nconst val FALLBACK = \"help\"",
                screen to "NjRowLead(\"shield\")\nNjRowLead(\"location_off\")\nicon = \"lock\"\n// icon = \"ghost\"\n",
            ),
        )
        assertThat(IconNames.findings(tree).map { it.path }).containsExactly("$screen:2")
    }

    @Test
    fun `the recorder class path has no network API`() {
        val closure = RecorderNetworkScan.closure(tree)
        assertThat(closure).containsAtLeast(":core:recorder", ":core:api", ":dal:api", ":contract")
        val findings = RecorderNetworkScan.findings(tree)
        assertWithMessage("Network on the recorder class path:\n" + findings.joinToString("\n"))
            .that(findings).isEmpty()
    }

    // Seeded replay violations.

    private val runtime = "core/detection/src/main/kotlin/dev/nightjar/mast/detection/runtime/exec/Clock.kt"
    private val analyzer =
        "core/detection/src/main/kotlin/dev/nightjar/mast/detection/analyzers/null_cipher/NullCipherAnalyzer.kt"

    @Test
    fun `an Android type in an analyzer always fails, in a runtime file unless it is an adapter`() {
        val android = "import android.os.SystemClock\nval t = SystemClock.elapsedRealtime()\n"
        val tree = MapTree(mapOf(runtime to android, analyzer to android))
        val plain = ReplayableDetection.androidFindings(tree, emptySet())
        assertThat(plain.findings.map { it.path }).containsExactly("$runtime:1", "$analyzer:1")
        val adapted = ReplayableDetection.androidFindings(tree, setOf(runtime, analyzer))
        assertThat(adapted.findings.map { it.path }).containsExactly("$analyzer:1")
        assertThat(adapted.findings.single().message).contains("plain JVM")
    }

    @Test
    fun `a Hilt module and a listed adapter in an analyzer folder pass, an unlisted one fails`() {
        val folder = "core/detection/src/main/kotlin/dev/nightjar/mast/detection/analyzers/null_cipher"
        val module = "import android.content.Context\n@Module\n@InstallIn(SingletonComponent::class)\nobject M\n"
        val adapter = "import android.content.Context\nclass AndroidReader(val context: Context)\n"
        val tree = MapTree(
            mapOf("$folder/NullCipherModule.kt" to module, "$folder/AndroidReader.kt" to adapter),
        )
        assertThat(ReplayableDetection.androidFindings(tree, setOf("$folder/AndroidReader.kt")).findings).isEmpty()
        assertThat(ReplayableDetection.androidFindings(tree, emptySet()).findings.map { it.path })
            .containsExactly("$folder/AndroidReader.kt:1")
    }

    @Test
    fun `annotations, comments and strings that name the phone process do not count, stale adapters do`() {
        val code = "import androidx.annotation.VisibleForTesting\n// android.os.Debug\nval p = \"com.android.phone\"\n"
        val tree = MapTree(mapOf(runtime to code))
        val result = ReplayableDetection.androidFindings(tree, setOf(runtime))
        assertThat(result.findings).isEmpty()
        assertThat(result.staleAdapters).containsExactly(runtime)
    }

    @Test
    fun `an implementation outside the detector package fails`() {
        val base = "core/detection/src/main/assets/analyzers"
        val tree = MapTree(
            mapOf(
                "$base/null-cipher.yaml" to "id: null_cipher\n" +
                    "implementation: kotlin:dev.nightjar.mast.detection.analyzers.null_cipher.NullCipherAnalyzer\n",
                "$base/silent-call.yaml" to
                    "id: silent_call\nimplementation: kotlin:dev.nightjar.mast.backend.qualcomm.SilentCall\n",
                "$base/rule-only.yaml" to "id: rule_only\nkind: sequence\n",
                "$base/odd.yaml" to "id: odd\nimplementation: \"java:Odd\"\n",
            ),
        )
        val findings = ReplayableDetection.implementationFindings(tree)
        assertThat(findings.map { it.path }).containsExactly("$base/odd.yaml", "$base/silent-call.yaml")
    }

    @Test
    fun `an Android replay module fails unless its command line runs in the local tests, a JVM one passes`() {
        val build = "replay/build.gradle.kts"
        val jvm = MapTree(mapOf(build to "plugins {\n    alias(libs.plugins.nightjar.jvm.application)\n}\n"))
        val android = MapTree(mapOf(build to "plugins {\n    alias(libs.plugins.nightjar.android.library)\n}\n"))
        val libraryWithCliTests = MapTree(
            mapOf(
                build to "plugins {\n    alias(libs.plugins.nightjar.android.library)\n}\n" +
                    "android {\n    sourceSets {\n        getByName(\"test\") {\n" +
                    "            kotlin.directories.add(\"src/cli/kotlin\")\n        }\n    }\n}\n",
            ),
        )
        val application = MapTree(mapOf(build to "plugins {\n    alias(libs.plugins.nightjar.android.application)\n}\n"))
        assertThat(ReplayableDetection.replayModuleFindings(jvm)).isEmpty()
        assertThat(ReplayableDetection.replayModuleFindings(libraryWithCliTests)).isEmpty()
        assertThat(ReplayableDetection.replayModuleFindings(android)).hasSize(1)
        assertThat(ReplayableDetection.replayModuleFindings(application)).hasSize(1)
        assertThat(ReplayableDetection.replayModuleFindings(MapTree(emptyMap()))).hasSize(1)
    }

    // Seeded mutating-call violations.

    private val providerApi = mapOf(
        "dal/api/src/main/kotlin/dev/nightjar/mast/dal/api/provider/RadioPolicyProvider.kt" to """
            public interface RadioPolicyProvider : Plugin {
                public suspend fun allowedNetTypes(sim: SimSlot): Set<NetType>
                public suspend fun setAllowedNetTypes(sim: SimSlot, types: Set<NetType>, txn: TxnId): ControlResult
            }
        """.trimIndent(),
        "dal/api/src/main/kotlin/dev/nightjar/mast/dal/api/provider/NvStore.kt" to """
            public interface NvStore : Plugin {
                public suspend fun read(path: String): ByteArray
                public suspend fun write(
                    path: String,
                    value: ByteArray,
                    txn: TxnId,
                ): ControlResult
            }
        """.trimIndent(),
    )

    @Test
    fun `mutating methods are the provider methods that take a transaction`() {
        val methods = MutatingCallScan.mutatingMethods(MapTree(providerApi))
        assertThat(methods).containsExactly(
            MutatingCallScan.Method("RadioPolicyProvider", "setAllowedNetTypes"),
            MutatingCallScan.Method("NvStore", "write"),
        )
    }

    @Test
    fun `a mutating call outside enforcement fails`() {
        val caller = "class Shortcut(private val radio: RadioPolicyProvider) {\n" +
            "    suspend fun go() {\n        radio.setAllowedNetTypes(sim, types, txn)\n    }\n}\n"
        val tree = MapTree(
            providerApi + mapOf(
                "ui/feature-protect/src/main/kotlin/x/Shortcut.kt" to caller,
                "core/enforcement/src/main/kotlin/x/actions/Block.kt" to caller,
                "oem/oplus/src/main/kotlin/x/OemAction.kt" to caller,
                "ui/feature-protect/src/test/kotlin/x/ShortcutTest.kt" to caller,
            ),
        )
        val findings = MutatingCallScan.findings(tree, MutatingCallScan.mutatingMethods(tree))
        assertThat(findings.map { it.path }).containsExactly("ui/feature-protect/src/main/kotlin/x/Shortcut.kt:3")
    }

    @Test
    fun `a stream write without the provider type, a read and a delegating provider pass`() {
        val stream = "fun save(out: java.io.OutputStream) { out.write(bytes) }\n"
        val read = "class Viewer(private val nv: NvStore) {\n    suspend fun show() = nv.read(\"/x\")\n}\n"
        val delegate = "class Logged(private val inner: NvStore) : NvStore by inner {\n" +
            "    override suspend fun write(path: String, value: ByteArray, txn: TxnId) =\n" +
            "        inner.write(path, value, txn)\n}\n"
        val tree = MapTree(
            providerApi + mapOf(
                "core/store/src/main/kotlin/x/Save.kt" to stream,
                "ui/feature-research/src/main/kotlin/x/Viewer.kt" to read,
                "app/src/main/kotlin/x/Logged.kt" to delegate,
            ),
        )
        assertThat(MutatingCallScan.findings(tree, MutatingCallScan.mutatingMethods(tree))).isEmpty()
    }

    // Seeded screenshot violations.

    private val screenPath =
        "ui/feature-settings/src/main/kotlin/dev/nightjar/mast/ui/settings/home/SettingsScreen.kt"
    private val screenCode =
        "@Composable\nfun SettingsScreen(vm: SettingsViewModel) {\n    SettingsContent(vm.state)\n}\n" +
            "@Composable\nprivate fun HelperScreen() {}\n@Composable\ninternal fun SettingsContent(state: State) {}\n"

    @Test
    fun `a screen without a screenshot test fails and names the test file`() {
        val result = ScreenshotCoverage.check(MapTree(mapOf(screenPath to screenCode)))
        assertThat(result.findings).hasSize(1)
        assertThat(result.findings.single().message)
            .contains("ui/feature-settings/src/test/kotlin/<package path>/SettingsScreenshotTest.kt")
    }

    @Test
    fun `a screenshot test of the screen or its content passes, a plain test or another module does not`() {
        val test = "ui/feature-settings/src/test/kotlin/x/SettingsScreenshotTest.kt"
        val byContent = "fun shot() { compose.setContent { SettingsContent(state) }; onRoot().captureRoboImage() }\n"
        val byScreen = "fun shot() { compose.setContent { SettingsScreen(vm) }; onRoot().captureRoboImage() }\n"
        val noCapture = "fun t() { compose.setContent { SettingsContent(state) } }\n"
        fun gaps(testPath: String, testCode: String) =
            ScreenshotCoverage.check(MapTree(mapOf(screenPath to screenCode, testPath to testCode))).findings
        assertThat(gaps(test, byContent)).isEmpty()
        assertThat(gaps(test, byScreen)).isEmpty()
        assertThat(gaps(test, noCapture)).hasSize(1)
        val other = "ui/feature-status/src/test/kotlin/x/SettingsScreenshotTest.kt"
        assertThat(gaps(other, byContent)).hasSize(1)
    }

    @Test
    fun `private screens are not screens, known gaps are skipped and stale gaps reported`() {
        assertThat(ScreenshotCoverage.screens(MapTree(mapOf(screenPath to screenCode))).map { it.name })
            .containsExactly("SettingsScreen")
        val known = setOf("ui/feature-settings:SettingsScreen", "ui/feature-gone:GoneScreen")
        val result = ScreenshotCoverage.check(MapTree(mapOf(screenPath to screenCode)), known)
        assertThat(result.findings).isEmpty()
        assertThat(result.staleGaps).containsExactly("ui/feature-gone:GoneScreen")
    }

    // Seeded recorder violations.

    private val recorderTree = mapOf(
        "core/recorder/build.gradle.kts" to "dependencies {\n    implementation(project(\":core:api\"))\n" +
            "    testImplementation(project(\":net:downloader\"))\n}\n",
        "core/api/build.gradle.kts" to "dependencies {\n    api(project(\":contract\"))\n}\n",
        "contract/build.gradle.kts" to "plugins {\n}\n",
        "core/api/src/main/kotlin/x/Links.kt" to "import java.net.URI\nval u = URI(\"nightjar://x\")\n",
    )

    @Test
    fun `the closure follows project dependencies but not test ones`() {
        assertThat(RecorderNetworkScan.closure(MapTree(recorderTree)))
            .containsExactly(":core:recorder", ":core:api", ":contract").inOrder()
        assertThat(RecorderNetworkScan.findings(MapTree(recorderTree))).isEmpty()
    }

    @Test
    fun `a network API in the recorder or a dependency fails`() {
        val tree = MapTree(
            recorderTree + mapOf(
                "core/recorder/src/main/kotlin/x/Upload.kt" to
                    "import java.net.HttpURLConnection\nimport okhttp3.OkHttpClient\n",
                "contract/src/main/kotlin/x/Net.kt" to "import java.net.*\nval s = java.net.Socket()\n",
                "core/recorder/src/test/kotlin/x/T.kt" to "import java.net.Socket\n",
            ),
        )
        val paths = RecorderNetworkScan.findings(tree).map { it.path }
        assertThat(paths).containsExactly(
            "core/recorder/src/main/kotlin/x/Upload.kt:1",
            "core/recorder/src/main/kotlin/x/Upload.kt:2",
            "contract/src/main/kotlin/x/Net.kt:1",
            "contract/src/main/kotlin/x/Net.kt:2",
        )
    }

    @Test
    fun `a network library in a build file of the closure fails`() {
        val tree = MapTree(
            recorderTree + (
                "core/api/build.gradle.kts" to
                    "dependencies {\n    api(project(\":contract\"))\n    implementation(libs.okhttp)\n}\n"
                ),
        )
        assertThat(RecorderNetworkScan.findings(tree).map { it.path }).containsExactly("core/api/build.gradle.kts:3")
    }

    @Test
    fun `network API names match exactly`() {
        assertThat(RecorderNetworkScan.networkApi("java.net.URI")).isNull()
        assertThat(RecorderNetworkScan.networkApi("java.net.URLDecoder")).isNull()
        assertThat(RecorderNetworkScan.networkApi("java.net.URL")).isEqualTo("java.net.URL")
        assertThat(RecorderNetworkScan.networkApi("okhttp3.Request.Builder")).isEqualTo("okhttp3.")
        assertThat(RecorderNetworkScan.networkApi("javax.inject.Inject")).isNull()
    }
}
