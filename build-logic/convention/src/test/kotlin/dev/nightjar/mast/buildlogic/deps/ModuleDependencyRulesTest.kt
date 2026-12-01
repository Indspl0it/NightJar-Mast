package dev.nightjar.mast.buildlogic.deps

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.buildlogic.deps.ModuleDependencyRules.Declared
import dev.nightjar.mast.buildlogic.deps.ModuleDependencyRules.Edge
import org.junit.Test

class ModuleDependencyRulesTest {
    private fun violations(module: String, vararg targets: String) =
        ModuleDependencyRules.violations(module, targets.map { Declared("implementation", it) })

    @Test
    fun coreModuleMayDependOnTheFrozenInterfacesOnly() {
        assertThat(violations(":core:detection", ":core:api", ":dal:api", ":contract")).isEmpty()
        val bad = violations(":core:detection", ":core:store")
        assertThat(bad).hasSize(1)
        assertThat(bad.single()).contains(":core:detection must not depend on :core:store")
    }

    @Test
    fun uiModuleMayDependOnTheFrozenInterfacesAndDesign() {
        assertThat(violations(":ui:feature-status", ":core:api", ":core:api:ui", ":dal:api", ":contract", ":ui:design")).isEmpty()
        assertThat(violations(":ui:feature-status", ":core:detection")).hasSize(1)
        assertThat(violations(":ui:feature-status", ":ui:feature-alerts")).hasSize(1)
    }

    @Test
    fun onlyTheAppWiresBackendsVendorModulesAndTheRegistry() {
        listOf(":backend:iradio3", ":oem:oplus", ":dal:registry").forEach { target ->
            assertThat(violations(":app", target)).isEmpty()
            assertThat(violations(":net:downloader", target)).hasSize(1)
            assertThat(violations(":quality:tests", target)).isEmpty()
            assertThat(violations(":replay", target)).isEmpty()
        }
    }

    @Test
    fun otherQualityModulesMayWireBackendsOnTestConfigurationsOnly() {
        fun on(configuration: String) =
            ModuleDependencyRules.violations(":quality:static", listOf(Declared(configuration, ":backend:iradio3")))
        assertThat(on("testImplementation")).isEmpty()
        assertThat(on("androidTestImplementation")).isEmpty()
        assertThat(on("debugImplementation")).hasSize(1)
        assertThat(on("implementation")).hasSize(1)
    }

    @Test
    fun backendsMayShareTheBridgeClient() {
        assertThat(violations(":backend:iradio3", ":backend:bridgeclient")).isEmpty()
        assertThat(violations(":backend:iradio3", ":backend:other")).hasSize(1)
        assertThat(violations(":oem:oplus", ":backend:bridgeclient")).hasSize(1)
    }

    @Test
    fun stubsLintChecksAndSelfAreIgnored() {
        assertThat(violations(":core:detection", ":hiddenapi-stubs", ":core:detection")).isEmpty()
        val lint = ModuleDependencyRules.violations(":core:detection", listOf(Declared("lintChecks", ":lint-rules")))
        assertThat(lint).isEmpty()
    }

    @Test
    fun otherModulesHaveNoLayerRule() {
        assertThat(violations(":net:downloader", ":core:api", ":contract")).isEmpty()
    }

    @Test
    fun httpClientFamiliesAreBanned() {
        assertThat(ModuleDependencyRules.bannedHttpClient("com.squareup.okhttp3", "okhttp")).isEqualTo("OkHttp")
        assertThat(ModuleDependencyRules.bannedHttpClient("io.ktor", "ktor-client-core")).isEqualTo("Ktor client")
        assertThat(ModuleDependencyRules.bannedHttpClient("com.squareup.retrofit2", "retrofit")).isEqualTo("Retrofit")
        assertThat(ModuleDependencyRules.bannedHttpClient("org.chromium.net", "cronet-embedded")).isEqualTo("Cronet")
        assertThat(ModuleDependencyRules.bannedHttpClient("com.android.volley", "volley")).isEqualTo("Volley")
        assertThat(ModuleDependencyRules.bannedHttpClient("org.apache.httpcomponents", "httpclient")).isEqualTo("Apache HttpClient")
        assertThat(ModuleDependencyRules.bannedHttpClient("io.ktor", "ktor-server-core")).isNull()
        assertThat(ModuleDependencyRules.bannedHttpClient("com.squareup.okio", "okio")).isNull()
        assertThat(ModuleDependencyRules.bannedHttpClient("com.squareup.okhttp3", "okhttp-bom")).isNull()
    }

    private fun edges(vararg pairs: Pair<String, String>) = pairs.map { (from, to) -> Edge(from, to) }

    private val map = ModuleDependencyRules.MAP
    private val mapLibre = "org.maplibre.gl:android-sdk"
    private val okHttp = "com.squareup.okhttp3:okhttp"
    private val okio = "com.squareup.okio:okio"

    @Test
    fun theMapModuleMayCarryOkHttpThroughMapLibre() {
        val graph = edges(map to mapLibre, mapLibre to okHttp, okHttp to okio)
        assertThat(ModuleDependencyRules.httpClientViolations(map, graph)).isEmpty()
    }

    @Test
    fun theAppMayCarryOkHttpThroughTheMapModuleAndMapLibre() {
        val graph = edges(":app" to map, ":app" to ":net:downloader", map to mapLibre, mapLibre to okHttp)
        assertThat(ModuleDependencyRules.httpClientViolations(":app", graph)).isEmpty()
    }

    @Test
    fun okHttpSplitIntoPlatformArtifactsStaysAllowedThroughMapLibre() {
        val graph = edges(map to mapLibre, mapLibre to okHttp, okHttp to "com.squareup.okhttp3:okhttp-android")
        assertThat(ModuleDependencyRules.httpClientViolations(map, graph)).isEmpty()
    }

    @Test
    fun aDirectOkHttpDependencyOfTheMapModuleFails() {
        val direct = edges(map to okHttp)
        assertThat(ModuleDependencyRules.httpClientViolations(map, direct)).hasSize(1)
        // Also when MapLibre brings the same OkHttp.
        val both = edges(map to mapLibre, mapLibre to okHttp, map to okHttp)
        val problems = ModuleDependencyRules.httpClientViolations(map, both)
        assertThat(problems).hasSize(1)
        assertThat(problems.single()).contains("only through MapLibre")
    }

    @Test
    fun okHttpThroughAnotherLibraryOfTheMapModuleFails() {
        val graph = edges(map to mapLibre, mapLibre to okHttp, map to "com.example:tiles", "com.example:tiles" to okHttp)
        assertThat(ModuleDependencyRules.httpClientViolations(map, graph)).hasSize(1)
    }

    @Test
    fun mapLibreThatTheAppDeclaresItselfDoesNotCarryOkHttp() {
        val graph = edges(":app" to mapLibre, mapLibre to okHttp)
        assertThat(ModuleDependencyRules.httpClientViolations(":app", graph)).hasSize(1)
        val mixed = edges(":app" to map, map to mapLibre, ":app" to mapLibre, mapLibre to okHttp)
        assertThat(ModuleDependencyRules.httpClientViolations(":app", mixed)).hasSize(1)
    }

    @Test
    fun okHttpThroughMapLibreInAnyOtherModuleFails() {
        for (module in listOf(":ui:feature-status", ":core:store", ":net:downloader-extra", ":ui:design")) {
            val graph = edges(module to mapLibre, mapLibre to okHttp)
            val problems = ModuleDependencyRules.httpClientViolations(module, graph)
            assertThat(problems).hasSize(1)
            assertThat(problems.single()).contains("$module must not have OkHttp on its runtime classpath")
        }
    }

    @Test
    fun theMapExceptionCoversOkHttpOnly() {
        val retrofit = "com.squareup.retrofit2:retrofit"
        val graph = edges(map to mapLibre, mapLibre to retrofit, mapLibre to "io.ktor:ktor-client-core")
        assertThat(ModuleDependencyRules.httpClientViolations(map, graph)).hasSize(2)
    }

    @Test
    fun aMapLibreArtifactOutsideTheSdkListCarriesNothing() {
        val graph = edges(map to "org.maplibre.gl:android-plugin-offline", "org.maplibre.gl:android-plugin-offline" to okHttp)
        assertThat(ModuleDependencyRules.httpClientViolations(map, graph)).hasSize(1)
    }

    @Test
    fun aGraphWithoutHttpClientsPasses() {
        assertThat(ModuleDependencyRules.httpClientViolations(":core:store", edges(":core:store" to okio))).isEmpty()
        assertThat(ModuleDependencyRules.httpClientViolations(":core:store", emptyList())).isEmpty()
    }

    @Test
    fun onlyShippedRuntimeClasspathsAreChecked() {
        assertThat(ModuleDependencyRules.isShippedRuntimeClasspath("runtimeClasspath")).isTrue()
        assertThat(ModuleDependencyRules.isShippedRuntimeClasspath("releaseRuntimeClasspath")).isTrue()
        assertThat(ModuleDependencyRules.isShippedRuntimeClasspath("testRuntimeClasspath")).isFalse()
        assertThat(ModuleDependencyRules.isShippedRuntimeClasspath("debugUnitTestRuntimeClasspath")).isFalse()
        assertThat(ModuleDependencyRules.isShippedRuntimeClasspath("debugCompileClasspath")).isFalse()
    }
}
