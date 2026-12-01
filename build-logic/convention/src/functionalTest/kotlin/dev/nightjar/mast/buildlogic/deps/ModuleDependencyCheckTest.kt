package dev.nightjar.mast.buildlogic.deps

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.buildlogic.SampleProject
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Test

/** Runs `checkModuleDependencies` in throwaway builds, with the configuration cache on. */
class ModuleDependencyCheckTest {
    private fun deps(vararg lines: String) = "dependencies {\n" + lines.joinToString("\n") { "    $it" } + "\n}"

    @Test
    fun allowedDependenciesPassAndAreServedFromTheConfigurationCache() {
        val sample = SampleProject("deps-allowed")
            .module(":contract", "nightjar.jvm.library")
            .module(":core:api", "nightjar.jvm.library")
            .module(":dal:api", "nightjar.jvm.library")
            .module(":ui:design", "nightjar.jvm.library")
            .module(":net:downloader", "nightjar.jvm.library", deps("implementation(libs.okhttp)"))
            .module(":backend:bridgeclient", "nightjar.jvm.library")
            .module(":backend:iradio3", "nightjar.jvm.library", deps("implementation(project(\":backend:bridgeclient\"))"))
            .module(":oem:oplus", "nightjar.jvm.library")
            .module(":dal:registry", "nightjar.jvm.library")
            .module(
                ":core:detection",
                "nightjar.jvm.library",
                deps("implementation(project(\":core:api\"))", "implementation(project(\":dal:api\"))", "implementation(project(\":contract\"))"),
            )
            .module(
                ":ui:feature-status",
                "nightjar.jvm.library",
                deps("implementation(project(\":core:api\"))", "implementation(project(\":ui:design\"))", "implementation(project(\":contract\"))"),
            )
            .module(
                ":quality:tests",
                "nightjar.jvm.library",
                deps("testImplementation(project(\":backend:iradio3\"))", "testImplementation(project(\":oem:oplus\"))"),
            )
            .module(":replay", "nightjar.jvm.library", deps("implementation(project(\":dal:registry\"))"))
            // A test-only HTTP client library does not ship and is allowed.
            .module(":core:store", "nightjar.jvm.library", deps("testImplementation(libs.okhttp)"))
            // The app reaches the HTTP client through the downloader, which is allowed.
            .module(
                ":app",
                "nightjar.jvm.library",
                deps(
                    "implementation(project(\":net:downloader\"))",
                    "implementation(project(\":backend:iradio3\"))",
                    "implementation(project(\":oem:oplus\"))",
                    "implementation(project(\":dal:registry\"))",
                    "implementation(project(\":core:detection\"))",
                ),
            )

        val first = sample.build("checkModuleDependencies")
        assertThat(first.task(":checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        assertThat(first.task(":app:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        assertThat(first.task(":net:downloader:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.SUCCESS)

        val second = sample.build("checkModuleDependencies")
        assertThat(second.output).contains("Reusing configuration cache")
        assertThat(second.task(":core:detection:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
    }

    @Test
    fun coreModuleDependingOnAnotherCoreModuleFailsAndNamesBoth() {
        val sample = SampleProject("deps-core")
            .module(":core:store", "nightjar.jvm.library")
            .module(":core:detection", "nightjar.jvm.library", deps("implementation(project(\":core:store\"))"))
        val result = sample.buildAndFail("checkModuleDependencies")
        assertThat(result.task(":core:detection:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.FAILED)
        assertThat(result.output).contains(":core:detection must not depend on :core:store")
    }

    @Test
    fun uiModuleDependingOnACoreImplementationFails() {
        val sample = SampleProject("deps-ui")
            .module(":core:detection", "nightjar.jvm.library")
            .module(":ui:feature-status", "nightjar.jvm.library", deps("implementation(project(\":core:detection\"))"))
        val result = sample.buildAndFail("checkModuleDependencies")
        assertThat(result.task(":ui:feature-status:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.FAILED)
        assertThat(result.output).contains(":ui:feature-status must not depend on :core:detection")
    }

    @Test
    fun onlyTheAppMayDependOnBackendsVendorModulesAndTheRegistry() {
        val sample = SampleProject("deps-wiring")
            .module(":backend:iradio3", "nightjar.jvm.library")
            .module(":oem:oplus", "nightjar.jvm.library")
            .module(":dal:registry", "nightjar.jvm.library")
            .module(":net:downloader", "nightjar.jvm.library", deps("implementation(project(\":backend:iradio3\"))"))
            .module(":core:alerts", "nightjar.jvm.library", deps("implementation(project(\":oem:oplus\"))"))
            .module(":ui:feature-status", "nightjar.jvm.library", deps("implementation(project(\":dal:registry\"))"))
        val result = sample.buildAndFail("checkModuleDependencies", "--continue")
        assertThat(result.output).contains(":net:downloader must not depend on :backend:iradio3")
        assertThat(result.output).contains(":core:alerts must not depend on :oem:oplus")
        assertThat(result.output).contains(":ui:feature-status must not depend on :dal:registry")
    }

    @Test
    fun aQualityModuleMayWireABackendOnTestConfigurationsOnly() {
        val ok = SampleProject("deps-quality-test")
            .module(":backend:iradio3", "nightjar.jvm.library")
            .module(":quality:static", "nightjar.jvm.library", deps("testImplementation(project(\":backend:iradio3\"))"))
        assertThat(ok.build("checkModuleDependencies").task(":quality:static:checkModuleDependencies")?.outcome)
            .isEqualTo(TaskOutcome.SUCCESS)

        val bad = SampleProject("deps-quality-main")
            .module(":backend:iradio3", "nightjar.jvm.library")
            .module(":quality:static", "nightjar.jvm.library", deps("implementation(project(\":backend:iradio3\"))"))
        val result = bad.buildAndFail("checkModuleDependencies")
        assertThat(result.task(":quality:static:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.FAILED)
        assertThat(result.output).contains(":quality:static must not depend on :backend:iradio3")
    }

    @Test
    fun aBackendMayNotDependOnAnotherBackendExceptTheBridgeClient() {
        val sample = SampleProject("deps-backend")
            .module(":backend:iradio3", "nightjar.jvm.library")
            .module(":backend:diag", "nightjar.jvm.library", deps("implementation(project(\":backend:iradio3\"))"))
        val result = sample.buildAndFail("checkModuleDependencies")
        assertThat(result.output).contains(":backend:diag must not depend on :backend:iradio3")
    }

    @Test
    fun anHttpClientOnARuntimeClasspathOutsideTheDownloaderFails() {
        val sample = SampleProject("deps-http")
            .module(":core:store", "nightjar.jvm.library", deps("implementation(libs.okhttp)"))
            .module(":net:downloader", "nightjar.jvm.library", deps("implementation(libs.okhttp)"))
        val result = sample.buildAndFail("checkModuleDependencies", "--continue")
        assertThat(result.task(":core:store:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.FAILED)
        assertThat(result.output).contains(":core:store must not have OkHttp on its runtime classpath")
        assertWithMessage("downloader").that(result.task(":net:downloader:checkModuleDependencies")?.outcome)
            .isEqualTo(TaskOutcome.SUCCESS)
    }

    @Test
    fun theMapModuleAndTheAppMayCarryOkHttpThroughMapLibre() {
        val sample = SampleProject("deps-map-maplibre")
            .module(":ui:feature-map", "nightjar.android.library", deps("implementation(libs.maplibre.android.sdk)"))
            .module(":app", "nightjar.android.application", deps("implementation(project(\":ui:feature-map\"))"))
        val result = sample.build("checkModuleDependencies")
        assertThat(result.task(":ui:feature-map:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        assertThat(result.task(":app:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
        // MapLibre does bring OkHttp, so the pass above comes from the exception, not from a
        // classpath without OkHttp.
        val classpath = sample.build(":ui:feature-map:dependencies", "--configuration", "releaseRuntimeClasspath").output
        assertThat(classpath).contains("com.squareup.okhttp3:okhttp")
    }

    @Test
    fun aDirectOkHttpDependencyOfTheMapModuleStillFails() {
        val sample = SampleProject("deps-map-direct")
            .module(
                ":ui:feature-map",
                "nightjar.android.library",
                deps("implementation(libs.maplibre.android.sdk)", "implementation(libs.okhttp)"),
            )
        val result = sample.buildAndFail("checkModuleDependencies")
        assertThat(result.task(":ui:feature-map:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.FAILED)
        assertThat(result.output).contains(":ui:feature-map must not have OkHttp on its runtime classpath")
        assertThat(result.output).contains("only through MapLibre")
    }

    @Test
    fun okHttpThroughMapLibreInAnyOtherModuleStillFails() {
        val sample = SampleProject("deps-map-other")
            .module(":ui:feature-status", "nightjar.android.library", deps("implementation(libs.maplibre.android.sdk)"))
            .module(":core:store", "nightjar.android.library", deps("implementation(libs.okhttp)"))
            .module(":app", "nightjar.android.application", deps("implementation(libs.maplibre.android.sdk)"))
        val result = sample.buildAndFail("checkModuleDependencies", "--continue")
        assertThat(result.task(":ui:feature-status:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.FAILED)
        assertThat(result.task(":core:store:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.FAILED)
        assertThat(result.task(":app:checkModuleDependencies")?.outcome).isEqualTo(TaskOutcome.FAILED)
        assertThat(result.output).contains(":ui:feature-status must not have OkHttp on its runtime classpath")
        assertThat(result.output).contains(":core:store must not have OkHttp on its runtime classpath")
        assertThat(result.output).contains(":app must not have OkHttp on its runtime classpath")
    }

    @Test
    fun anHttpClientThatArrivesThroughAnotherLibraryFails() {
        val sample = SampleProject("deps-http-transitive")
            .module(":dal:probe", "nightjar.jvm.library", deps("implementation(\"com.squareup.retrofit2:retrofit:2.11.0\")"))
        val result = sample.buildAndFail("checkModuleDependencies")
        assertThat(result.output).contains(":dal:probe must not have Retrofit on its runtime classpath")
        assertThat(result.output).contains(":dal:probe must not have OkHttp on its runtime classpath")
    }
}
