package dev.nightjar.mast.buildlogic

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Test
import java.io.File

/**
 * Applies each convention plugin to a sample module of its kind in a throwaway build and checks
 * that the module builds with that plugin only, and that the conventions hold.
 */
class ConventionPluginsTest {
    @Test
    fun aSampleModuleOfEachKindBuildsWithItsPluginOnly() {
        val sample = fullSample("all-kinds")

        val result = sample.build(
            "assembleDebug",
            ":app:assembleBenchmark",
            ":replay:installDist",
            ":replay:run",
            ":lint-rules:jar",
            "nightjarUnit",
            "nightjarReplay",
            "nightjarStaticChecks",
            "nightjarLint",
        )
        assertThat(result.output).contains("replay sample runs")
        assertWithMessage("Gradle deprecations").that(result.output).doesNotContain("Deprecated Gradle features were used")

        // The app APK: application id, minSdk and targetSdk from the catalog.
        val debugApk = sample.dir.resolve("app/build/outputs/apk/debug/app-debug.apk")
        assertWithMessage("debug APK").that(debugApk.isFile).isTrue()
        val manifest = mergedManifest(sample.dir.resolve("app"))
        assertThat(manifest).contains("package=\"dev.nightjar.mast\"")
        assertThat(manifest).contains("android:minSdkVersion=\"${catalogVersion("androidMinSdk")}\"")
        assertThat(manifest).contains("android:targetSdkVersion=\"${catalogVersion("androidTargetSdk")}\"")

        // Library namespaces follow the module package rule.
        mapOf(
            "core/detection" to "dev.nightjar.mast.detection",
            "ui/feature-status" to "dev.nightjar.mast.ui.status",
            "core/api/ui" to "dev.nightjar.mast.core.api.ui",
        ).forEach { (module, namespace) ->
            assertThat(mergedManifest(sample.dir.resolve(module))).contains("package=\"$namespace\"")
        }

        // The benchmark build type is release-like and signed with the debug key.
        val benchmarkApk = sample.dir.resolve("app/build/outputs/apk/benchmark/app-benchmark.apk")
        assertWithMessage("signed benchmark APK").that(benchmarkApk.isFile).isTrue()
        assertWithMessage("benchmark APK carries an APK signing block").that(hasSigningBlock(benchmarkApk)).isTrue()
        assertWithMessage("no unsigned benchmark APK").that(
            sample.dir.resolve("app/build/outputs/apk/benchmark/app-benchmark-unsigned.apk").exists(),
        ).isFalse()
        assertThat(mergedManifest(sample.dir.resolve("app"), "benchmark")).doesNotContain("android:debuggable=\"true\"")

        // Every module compiles for the JVM toolchain in the catalog (Java 17 = class version 61).
        val expectedMajor = 44 + catalogVersion("jvmToolchain").toInt()
        listOf("core/api", "dal/api", "core/detection", "ui/design", "ui/feature-status", "replay", "quality").forEach { module ->
            val markers = sample.dir.resolve("$module/build").walkTopDown().filter { it.name == "ModuleMarker.class" }.toList()
            assertWithMessage("compiled marker in $module").that(markers).isNotEmpty()
            markers.forEach { assertWithMessage("class version of $it").that(classMajorVersion(it)).isEqualTo(expectedMajor) }
        }

        // Aggregates ran the matching task of every module that has one.
        listOf(
            ":core:api:test",
            ":core:detection:testDebugUnitTest",
            ":replay:test",
            ":core:api:ktlintCheck",
            ":ui:feature-status:ktlintCheck",
            ":app:ktlintCheck",
            ":core:api:lint",
            ":ui:feature-status:lintDebug",
            ":app:lintDebug",
        ).forEach { path ->
            assertWithMessage(path).that(result.task(path)?.outcome)
                .isAnyOf(TaskOutcome.SUCCESS, TaskOutcome.UP_TO_DATE, TaskOutcome.NO_SOURCE)
        }
        val unitReport = sample.dir.resolve(
            "core/detection/build/test-results/testDebugUnitTest/TEST-dev.nightjar.mast.detection.ModuleMarkerTest.xml",
        )
        assertWithMessage("unit test report of :core:detection").that(unitReport.isFile).isTrue()
        assertThat(unitReport.readText()).contains("tests=\"1\" skipped=\"0\" failures=\"0\" errors=\"0\"")
    }

    @Test
    fun aggregatesDependOnTheMatchingTaskOfEveryModule() {
        val sample = fullSample("aggregates")
        val result = sample.build(
            "nightjarUnit",
            "nightjarLint",
            "nightjarReplay",
            "nightjarScreenshot",
            "nightjarProfileLint",
            "nightjarStaticChecks",
            "checkModuleDependencies",
            "--dry-run",
        )
        val planned = result.output.lines().filter { it.endsWith(" SKIPPED") }.map { it.removeSuffix(" SKIPPED") }
        assertThat(planned).containsAtLeast(
            ":core:api:test",
            ":core:detection:testDebugUnitTest",
            ":app:testDebugUnitTest",
            ":replay:test",
            ":core:api:lint",
            ":core:detection:lintDebug",
            ":app:lintDebug",
            ":core:api:ktlintCheck",
            ":core:detection:ktlintCheck",
            ":nightjarUnit",
            ":nightjarLint",
            ":nightjarReplay",
            ":nightjarScreenshot",
            ":nightjarProfileLint",
            ":nightjarStaticChecks",
            ":checkModuleDependencies",
        )
        // Only the debug variant of Android modules, and the custom rules do not lint themselves.
        assertThat(planned).doesNotContain(":core:detection:testReleaseUnitTest")
        assertThat(planned).doesNotContain(":core:detection:lintRelease")
        assertThat(planned).doesNotContain(":lint-rules:lint")
    }

    @Test
    fun aggregatesPassWhenNoModuleRegistersTheirTask() {
        val sample = SampleProject("no-modules")
        val result = sample.build(
            "nightjarUnit",
            "nightjarLint",
            "nightjarReplay",
            "nightjarScreenshot",
            "nightjarProfileLint",
            "nightjarStaticChecks",
            "checkModuleDependencies",
        )
        ModuleRules.aggregates.forEach { aggregate ->
            assertWithMessage(aggregate.name).that(result.task(":${aggregate.name}")?.outcome).isEqualTo(TaskOutcome.UP_TO_DATE)
        }
        val listed = sample.build("tasks", "--group", NightjarRootPlugin.GROUP).output
        ModuleRules.aggregates.forEach { assertThat(listed).contains(it.name + " - ") }
    }

    @Test
    fun rootPluginRefusesToBeAppliedToAModule() {
        val sample = SampleProject("root-in-module").module(":core:context", "nightjar.root")
        val result = sample.buildAndFail("help")
        assertThat(result.output).contains("nightjar.root belongs in the root build script only")
    }

    @Test
    fun explicitApiModeIsOnOnlyForTheFrozenApiModules() {
        val leaky = { pkg: String -> "package $pkg\n\nclass Leaky {\n    fun value(): Int = 1\n}\n" }
        val sample = SampleProject("explicit-api")
            .module(":core:api", "nightjar.jvm.library")
            .file("core/api/src/main/kotlin/dev/nightjar/mast/core/api/Leaky.kt", leaky("dev.nightjar.mast.core.api"))
            .module(":dal:api", "nightjar.android.library")
            .file("dal/api/src/main/kotlin/dev/nightjar/mast/dal/api/Leaky.kt", leaky("dev.nightjar.mast.dal.api"))
            .module(":core:context", "nightjar.jvm.library")
            .file("core/context/src/main/kotlin/dev/nightjar/mast/context/Leaky.kt", leaky("dev.nightjar.mast.context"))

        assertThat(sample.build(":core:context:compileKotlin").task(":core:context:compileKotlin")?.outcome)
            .isEqualTo(TaskOutcome.SUCCESS)
        val failed = sample.buildAndFail(":core:api:compileKotlin", ":dal:api:compileDebugKotlin", "--continue")
        assertThat(failed.task(":core:api:compileKotlin")?.outcome).isEqualTo(TaskOutcome.FAILED)
        assertThat(failed.task(":dal:api:compileDebugKotlin")?.outcome).isEqualTo(TaskOutcome.FAILED)
        assertThat(failed.output).contains("Visibility must be specified in explicit API mode")
    }

    @Test
    fun kotlinWarningsFailTheBuildInCiOnly() {
        val deprecatedCall = { pkg: String ->
            """
            package $pkg

            @Deprecated("old")
            internal fun old(): Int = 1

            @Suppress("unused")
            internal fun caller(): Int = old()
            """
        }
        val sample = SampleProject("ci-warnings")
            .module(":core:context", "nightjar.jvm.library")
            .file("core/context/src/main/kotlin/dev/nightjar/mast/context/Old.kt", deprecatedCall("dev.nightjar.mast.context"))
            .module(":core:store", "nightjar.android.library")
            .file("core/store/src/main/kotlin/dev/nightjar/mast/store/Old.kt", deprecatedCall("dev.nightjar.mast.store"))
        val tasks = arrayOf(":core:context:compileKotlin", ":core:store:compileDebugKotlin")

        // A CI runner sets CI=true for every process; the local case needs it off.
        val local = sample.build(*tasks, environment = mapOf("CI" to "false"))
        tasks.forEach { assertThat(local.task(it)?.outcome).isEqualTo(TaskOutcome.SUCCESS) }

        val byProperty = sample.buildAndFail(*tasks, "--continue", "-P${ModuleRules.CI_PROPERTY}=true")
        tasks.forEach { assertThat(byProperty.task(it)?.outcome).isEqualTo(TaskOutcome.FAILED) }
        assertThat(byProperty.output).contains("warnings found and -Werror specified")

        val byEnvironment = sample.buildAndFail(":core:context:compileKotlin", environment = mapOf("CI" to "true"))
        assertThat(byEnvironment.task(":core:context:compileKotlin")?.outcome).isEqualTo(TaskOutcome.FAILED)
    }

    @Test
    fun stubProjectsAreRejectedOnRuntimeConfigurations() {
        val sample = SampleProject("stubs-at-runtime")
            .module(":hiddenapi-stubs", "nightjar.compileonly.stubs")
            .module(":core:alerts", "nightjar.android.library", "dependencies {\n    implementation(project(\":hiddenapi-stubs\"))\n}")
        val result = sample.buildAndFail("help")
        assertThat(result.output).contains(":core:alerts declares stub project :hiddenapi-stubs on \"implementation\"")
    }

    @Test
    fun stubsPluginRefusesAProjectThatIsNotAStub() {
        val sample = SampleProject("stubs-name").module(":hook", "nightjar.compileonly.stubs")
        assertThat(sample.buildAndFail("help").output).contains("must end in \"-stubs\"")
    }

    @Test
    fun lintRulesAreAttachedAndStubsStayOutOfTheApk() {
        val sample = fullSample("dependencies")
        val output = sample.build(
            ":quality:dependencies", "--configuration", "lintChecks",
        ).output
        assertThat(output).contains("project ':lint-rules'")

        val detection = sample.build(":core:detection:dependencies", "--configuration", "debugCompileClasspath").output
        assertThat(detection).contains("project ':hiddenapi-stubs'")
        val app = sample.build(":app:dependencies", "--configuration", "debugRuntimeClasspath").output
        assertThat(app).contains("project ':core:detection'")
        assertThat(app).doesNotContain("project ':hiddenapi-stubs'")
        assertThat(app).contains("project ':quality'")
        val release = sample.build(":app:dependencies", "--configuration", "releaseRuntimeClasspath").output
        assertThat(release).doesNotContain("project ':quality'")
    }

    @Test
    fun buildHooksAreCalledForEveryModuleAndTheRoot() {
        val printHooks =
            """
            tasks.register("printHooks") {
                val label = path
                val calledHooks = project.extra.properties["nightjar.hooks"]?.toString() ?: "none"
                doLast { println("hooks " + label + " = " + calledHooks) }
            }
            """
        val sample = SampleProject("hooks")
            .file("build.gradle.kts", "plugins {\n    id(\"nightjar.root\")\n}\n" + printHooks.trimIndent())
            .module(":app", "nightjar.android.application", printHooks)
            .module(":core:store", "nightjar.android.library", printHooks)
            .module(":core:api", "nightjar.jvm.library", printHooks)
            .module(":replay", "nightjar.jvm.application", printHooks)
            .module(":quality:tests", "nightjar.android.test", printHooks)
            .module(":hiddenapi-stubs", "nightjar.compileonly.stubs", printHooks)
        val reported = sample.build("printHooks").output.lines().map { it.trim() }.filter { it.startsWith("hooks ") }
        val moduleHooks = "moduleDependencyCheck,stubLeakCheck,reproducibleBuilds"
        val allHooks = "$moduleHooks,dataSigning,apkSigning"
        assertThat(reported).containsExactly(
            "hooks :printHooks = $allHooks",
            "hooks :app:printHooks = $allHooks",
            "hooks :core:store:printHooks = $moduleHooks",
            "hooks :core:api:printHooks = $moduleHooks",
            "hooks :replay:printHooks = $moduleHooks",
            "hooks :quality:tests:printHooks = $moduleHooks",
            "hooks :hiddenapi-stubs:printHooks = $moduleHooks",
        )
    }

    @Test
    fun androidNamespaceGetsAnUnderscoreAfterAJavaKeyword() {
        val sample = SampleProject("keyword-namespace")
            .module(":oem:native", "nightjar.android.library")
            .file("oem/native/src/main/res/values/strings.xml", "<resources>\n    <string name=\"probe\">probe</string>\n</resources>")
            .file(
                "oem/native/src/main/kotlin/dev/nightjar/mast/oem/native/Probe.kt",
                "package dev.nightjar.mast.oem.native\n\ninternal object Probe {\n    val text: Int = dev.nightjar.mast.oem.native_.R.string.probe\n}\n",
            )
        assertThat(sample.build(":oem:native:assembleDebug").task(":oem:native:compileDebugKotlin")?.outcome)
            .isEqualTo(TaskOutcome.SUCCESS)
        assertThat(mergedManifest(sample.dir.resolve("oem/native"))).contains("package=\"dev.nightjar.mast.oem.native_\"")
    }

    /** A sample with one module per plugin, at the repository paths the plugins have rules for. */
    private fun fullSample(name: String): SampleProject = SampleProject(name)
        .module(
            ":app",
            "nightjar.android.application",
            """
            dependencies {
                implementation(project(":ui:feature-status"))
                implementation(project(":core:detection"))
                debugImplementation(project(":quality"))
            }
            """,
        )
        .file(
            "app/src/main/AndroidManifest.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application android:name="dev.nightjar.mast.app.SampleApplication" android:label="Sample" />
            </manifest>
            """,
        )
        .kotlin(
            "app",
            "dev.nightjar.mast.app",
            "SampleApplication",
            """
            import android.app.Application
            import dagger.hilt.android.HiltAndroidApp

            @HiltAndroidApp
            class SampleApplication : Application()
            """,
        )
        .marker("app", "dev.nightjar.mast.app")
        .module(":core:api", "nightjar.jvm.library")
        .kotlin(
            "core/api",
            "dev.nightjar.mast.core.api",
            "Detector",
            """
            public fun interface Detector {
                public fun name(): String
            }
            """,
        )
        .marker("core/api", "dev.nightjar.mast.core.api")
        .module(":dal:api", "nightjar.android.library")
        .kotlin(
            "dal/api",
            "dev.nightjar.mast.dal.api",
            "Provider",
            """
            public interface Provider {
                public val id: String
            }
            """,
        )
        .marker("dal/api", "dev.nightjar.mast.dal.api")
        .module(":contract", "nightjar.wire")
        .file(
            "contract/src/main/proto/nightjar/sample/ping.proto",
            """
            syntax = "proto3";
            package nightjar.sample;
            option java_package = "dev.nightjar.mast.contract.sample";
            message Ping {
              string note = 1;
            }
            """,
        )
        .kotlin(
            "contract",
            "dev.nightjar.mast.contract",
            "Pings",
            """
            import dev.nightjar.mast.contract.sample.Ping

            public object Pings {
                public fun hello(): Ping = Ping(note = "hello")
            }
            """,
        )
        .marker("contract", "dev.nightjar.mast.contract")
        .module(":hiddenapi-stubs", "nightjar.compileonly.stubs")
        .file(
            "hiddenapi-stubs/src/main/java/dev/nightjar/mast/hiddenapistubs/HiddenRadio.java",
            """
            package dev.nightjar.mast.hiddenapistubs;

            public final class HiddenRadio {
                public static int version() {
                    throw new RuntimeException("Stub!");
                }
            }
            """,
        )
        .module(":core:detection", "nightjar.hilt", "dependencies {\n    compileOnly(project(\":hiddenapi-stubs\"))\n}")
        .kotlin(
            "core/detection",
            "dev.nightjar.mast.detection",
            "DetectionModule",
            """
            import dagger.Module
            import dagger.Provides
            import dagger.hilt.InstallIn
            import dagger.hilt.components.SingletonComponent
            import dev.nightjar.mast.hiddenapistubs.HiddenRadio

            @Module
            @InstallIn(SingletonComponent::class)
            object DetectionModule {
                @Provides
                fun detectionName(): String = ModuleMarker.NAME

                fun radioVersion(): Int = HiddenRadio.version()
            }
            """,
        )
        .marker("core/detection", "dev.nightjar.mast.detection")
        .file(
            "core/detection/src/test/kotlin/dev/nightjar/mast/detection/ModuleMarkerTest.kt",
            """
            package dev.nightjar.mast.detection

            import com.google.common.truth.Truth.assertThat
            import org.junit.Test

            class ModuleMarkerTest {
                @Test
                fun markerNamesTheModule() {
                    assertThat(ModuleMarker.NAME).isEqualTo("dev.nightjar.mast.detection")
                }
            }
            """,
        )
        .module(":ui:design", "nightjar.android.library.compose")
        .kotlin(
            "ui/design",
            "dev.nightjar.mast.ui.design",
            "Headline",
            """
            import androidx.compose.material3.Text
            import androidx.compose.runtime.Composable

            @Composable
            fun Headline(text: String) {
                Text(text = text)
            }
            """,
        )
        .marker("ui/design", "dev.nightjar.mast.ui.design")
        .module(":core:api:ui", "nightjar.android.library.compose")
        .marker("core/api/ui", "dev.nightjar.mast.core.api.ui")
        .module(":ui:feature-status", "nightjar.android.feature")
        .kotlin(
            "ui/feature-status",
            "dev.nightjar.mast.ui.status",
            "StatusScreen",
            """
            import androidx.compose.runtime.Composable
            import androidx.lifecycle.ViewModel
            import dagger.hilt.android.lifecycle.HiltViewModel
            import dev.nightjar.mast.contract.Pings
            import dev.nightjar.mast.ui.design.Headline
            import javax.inject.Inject

            @HiltViewModel
            class StatusViewModel
            @Inject
            constructor() : ViewModel() {
                val note: String = Pings.hello().note
            }

            @Composable
            fun StatusScreen(viewModel: StatusViewModel) {
                Headline(text = viewModel.note)
            }
            """,
        )
        .marker("ui/feature-status", "dev.nightjar.mast.ui.status")
        .module(":quality", "nightjar.android.library")
        .marker("quality", "dev.nightjar.mast.quality")
        .module(":quality:tests", "nightjar.android.test")
        .kotlin(
            "quality/tests",
            "dev.nightjar.mast.quality.tests",
            "SmokeTest",
            """
            import androidx.test.ext.junit.runners.AndroidJUnit4
            import org.junit.Test
            import org.junit.runner.RunWith

            @RunWith(AndroidJUnit4::class)
            class SmokeTest {
                @Test
                fun runs() {
                    check(true)
                }
            }
            """,
        )
        .module(":replay", "nightjar.jvm.application")
        .kotlin(
            "replay",
            "dev.nightjar.mast.replay",
            "Main",
            """
            fun main() {
                println("replay sample runs")
            }
            """,
        )
        .marker("replay", "dev.nightjar.mast.replay")
        .file(
            "replay/src/test/kotlin/dev/nightjar/mast/replay/ReplayTest.kt",
            """
            package dev.nightjar.mast.replay

            import kotlin.test.Test
            import kotlin.test.assertEquals

            class ReplayTest {
                @Test
                fun markerNamesTheModule() {
                    assertEquals("dev.nightjar.mast.replay", ModuleMarker.NAME)
                }
            }
            """,
        )
        .module(
            ":lint-rules",
            "nightjar.jvm.library",
            """
            dependencies {
                compileOnly(libs.android.lint.api)
            }
            tasks.jar {
                manifest {
                    attributes("Lint-Registry-v2" to "dev.nightjar.mast.lintrules.SampleIssueRegistry")
                }
            }
            """,
        )
        .kotlin(
            "lint-rules",
            "dev.nightjar.mast.lintrules",
            "SampleIssueRegistry",
            """
            import com.android.tools.lint.client.api.IssueRegistry
            import com.android.tools.lint.client.api.Vendor
            import com.android.tools.lint.detector.api.CURRENT_API
            import com.android.tools.lint.detector.api.Issue

            class SampleIssueRegistry : IssueRegistry() {
                override val issues: List<Issue> = emptyList()
                override val api: Int = CURRENT_API
                override val vendor: Vendor = Vendor(vendorName = "NightJar sample")
            }
            """,
        )

    private fun SampleProject.kotlin(module: String, pkg: String, fileName: String, body: String): SampleProject =
        file("$module/src/main/kotlin/${pkg.replace('.', '/')}/$fileName.kt", "package $pkg\n\n${body.trimIndent()}\n")

    /** The placeholder every module holds: an internal marker object in the module's package. */
    private fun SampleProject.marker(module: String, pkg: String): SampleProject =
        kotlin(module, pkg, "ModuleMarker", "internal object ModuleMarker {\n    const val NAME: String = \"$pkg\"\n}")

    private fun mergedManifest(module: File, variant: String = "debug"): String {
        val manifests = module.resolve("build/intermediates").walkTopDown()
            .filter { it.name == "AndroidManifest.xml" && it.path.contains("merged_manifest") && it.invariantSeparatorsPath.contains("/$variant/") }
            .toList()
        assertWithMessage("merged $variant manifest in $module").that(manifests).isNotEmpty()
        return manifests.first().readText()
    }

    /** APK Signature Scheme v2+ stores its block, ending in this magic, before the zip directory. */
    private fun hasSigningBlock(apk: File): Boolean =
        String(apk.readBytes(), Charsets.ISO_8859_1).contains("APK Sig Block 42")

    private fun catalogVersion(alias: String): String =
        Regex("""^$alias\s*=\s*"([^"]+)"""", RegexOption.MULTILINE)
            .find(File(System.getProperty("nightjar.catalog")).readText())?.groupValues?.get(1)
            ?: error("The catalog has no version $alias.")
}
