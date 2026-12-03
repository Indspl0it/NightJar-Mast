package dev.nightjar.mast.buildlogic

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Assert.assertThrows
import org.junit.Test

class ModuleRulesTest {
    @Test
    fun appKeepsTheBaseNamespaceAndHasSourcesInTheAppPackage() {
        assertThat(ModuleRules.namespaceFor(":app")).isEqualTo("dev.nightjar.mast")
        assertThat(ModuleRules.APPLICATION_ID).isEqualTo("dev.nightjar.mast")
        assertThat(ModuleRules.packageFor(":app")).isEqualTo("dev.nightjar.mast.app")
        assertThat(ModuleRules.packageFor(":")).isEqualTo("dev.nightjar.mast")
    }

    @Test
    fun modulePackageFollowsTheModulePath() {
        assertThat(ModuleRules.packageFor(":backend:iradio3")).isEqualTo("dev.nightjar.mast.backend.iradio3")
        assertThat(ModuleRules.packageFor(":dal:api")).isEqualTo("dev.nightjar.mast.dal.api")
        assertThat(ModuleRules.packageFor(":quality:tests")).isEqualTo("dev.nightjar.mast.quality.tests")
        assertThat(ModuleRules.packageFor(":hiddenapi-stubs")).isEqualTo("dev.nightjar.mast.hiddenapistubs")
        assertThat(ModuleRules.packageFor(":lint-rules")).isEqualTo("dev.nightjar.mast.lintrules")
    }

    @Test
    fun coreModulesDropCoreExceptTheFrozenApi() {
        assertThat(ModuleRules.packageFor(":core:detection")).isEqualTo("dev.nightjar.mast.detection")
        assertThat(ModuleRules.packageFor(":core:enforcement")).isEqualTo("dev.nightjar.mast.enforcement")
        assertThat(ModuleRules.packageFor(":core:api")).isEqualTo("dev.nightjar.mast.core.api")
        assertThat(ModuleRules.packageFor(":core:api:ui")).isEqualTo("dev.nightjar.mast.core.api.ui")
    }

    @Test
    fun featureModulesDropTheFeaturePrefix() {
        assertThat(ModuleRules.packageFor(":ui:feature-status")).isEqualTo("dev.nightjar.mast.ui.status")
        assertThat(ModuleRules.packageFor(":ui:feature-onboarding")).isEqualTo("dev.nightjar.mast.ui.onboarding")
        assertThat(ModuleRules.packageFor(":ui:design")).isEqualTo("dev.nightjar.mast.ui.design")
    }

    @Test
    fun downloaderDropsNet() {
        assertThat(ModuleRules.packageFor(":net:downloader")).isEqualTo("dev.nightjar.mast.downloader")
    }

    @Test
    fun javaKeywordSegmentsGetATrailingUnderscoreInTheNamespaceOnly() {
        assertThat(ModuleRules.packageFor(":quality:static")).isEqualTo("dev.nightjar.mast.quality.static")
        assertThat(ModuleRules.namespaceFor(":quality:static")).isEqualTo("dev.nightjar.mast.quality.static_")
        assertThat(ModuleRules.namespaceFor(":oem:native")).isEqualTo("dev.nightjar.mast.oem.native_")
        assertThat(ModuleRules.namespaceFor(":core:detection")).isEqualTo("dev.nightjar.mast.detection")
    }

    @Test
    fun everyProjectOfTheRepositoryGetsAValidPackageAndNamespace() {
        val identifier = Regex("[a-z][a-z0-9]*_?")
        repositoryProjects.forEach { path ->
            listOf(ModuleRules.packageFor(path), ModuleRules.namespaceFor(path)).forEach { name ->
                assertWithMessage(path).that(name.split('.').all { identifier.matches(it) }).isTrue()
            }
            assertWithMessage(path).that(ModuleRules.namespaceFor(path).split('.').none { it in ModuleRules.javaKeywords }).isTrue()
        }
        assertThat(repositoryProjects.map(ModuleRules::packageFor).toSet()).hasSize(repositoryProjects.size)
        assertThat(repositoryProjects.map(ModuleRules::namespaceFor).toSet()).hasSize(repositoryProjects.size)
    }

    @Test
    fun pathsThatCannotBePackagesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { ModuleRules.packageFor(":3d") }
        assertThrows(IllegalArgumentException::class.java) { ModuleRules.packageFor(":--") }
    }

    @Test
    fun explicitApiModeCoversExactlyTheFrozenApiModules() {
        assertThat(ModuleRules.explicitApiModules).containsExactly(":contract", ":core:api", ":dal:api")
    }

    @Test
    fun stubProjectsAreRecognisedByName() {
        assertThat(ModuleRules.isStubsProject(":hiddenapi-stubs")).isTrue()
        assertThat(ModuleRules.isStubsProject(":xposed-stubs")).isTrue()
        assertThat(ModuleRules.isStubsProject(":hook")).isFalse()
        assertThat(ModuleRules.isStubsProject(":core:stubsfree")).isFalse()
    }

    @Test
    fun runtimeDeclarationsAreTheOnesThatReachAnApk() {
        listOf("implementation", "api", "runtimeOnly", "debugImplementation", "testImplementation", "releaseApi", "testRuntimeOnly")
            .forEach { assertThat(ModuleRules.isRuntimeDeclaration(it)).isTrue() }
        listOf("compileOnly", "compileOnlyApi", "debugCompileOnly", "lintChecks", "ksp", "annotationProcessor", "testCompileOnly")
            .forEach { assertThat(ModuleRules.isRuntimeDeclaration(it)).isFalse() }
    }

    @Test
    fun apiLevelsAcceptMajorAndMinorReleases() {
        assertThat(ModuleRules.apiLevel("37")).isEqualTo(ModuleRules.ApiLevel(37, null))
        assertThat(ModuleRules.apiLevel("37.1")).isEqualTo(ModuleRules.ApiLevel(37, 1))
        listOf("", "37.1.2", "37.x", "-1", "thirty").forEach { text ->
            assertThrows(IllegalArgumentException::class.java) { ModuleRules.apiLevel(text) }
        }
    }

    @Test
    fun warningsBecomeErrorsOnlyInCi() {
        assertThat(ModuleRules.warningsAsErrors(null, null)).isFalse()
        assertThat(ModuleRules.warningsAsErrors("false", "")).isFalse()
        assertThat(ModuleRules.warningsAsErrors("true", null)).isTrue()
        assertThat(ModuleRules.warningsAsErrors("TRUE", null)).isTrue()
        assertThat(ModuleRules.warningsAsErrors(null, "true")).isTrue()
    }

    @Test
    fun theSevenAggregatesExist() {
        assertThat(ModuleRules.aggregates.map { it.name }).containsExactly(
            "nightjarUnit",
            "nightjarLint",
            "nightjarReplay",
            "nightjarScreenshot",
            "nightjarProfileLint",
            "nightjarStaticChecks",
            "checkModuleDependencies",
        )
    }

    @Test
    fun anAggregateTakesNothingFromAModuleWithoutTheTask() {
        ModuleRules.aggregates.forEach { aggregate ->
            assertThat(aggregate.tasksOf(":core:detection", setOf("assemble", "build"))).isEmpty()
        }
    }

    @Test
    fun unitAndLintAggregatesTakeTheDebugVariantOfAndroidModules() {
        val android = setOf("test", "testDebugUnitTest", "testReleaseUnitTest", "lint", "lintDebug", "lintRelease")
        assertThat(aggregate("nightjarUnit").tasksOf(":core:store", android)).containsExactly("testDebugUnitTest")
        assertThat(aggregate("nightjarLint").tasksOf(":core:store", android)).containsExactly("lintDebug")
        val jvm = setOf("test", "lint")
        assertThat(aggregate("nightjarUnit").tasksOf(":core:api", jvm)).containsExactly("test")
        assertThat(aggregate("nightjarLint").tasksOf(":core:api", jvm)).containsExactly("lint")
    }

    @Test
    fun replayAggregateRunsTheReplayModuleTests() {
        assertThat(aggregate("nightjarReplay").tasksOf(":replay", setOf("test"))).containsExactly("test")
        assertThat(aggregate("nightjarReplay").tasksOf(":core:detection", setOf("test"))).isEmpty()
        assertThat(aggregate("nightjarReplay").tasksOf(":core:correlation", setOf("replayTest"))).containsExactly("replayTest")
    }

    @Test
    fun staticChecksTakeEveryAnalyserAModuleRegisters() {
        assertThat(aggregate("nightjarStaticChecks").tasksOf(":core:api", setOf("ktlintCheck", "detekt")))
            .containsExactly("ktlintCheck", "detekt")
    }

    private fun aggregate(name: String) = ModuleRules.aggregates.single { it.name == name }

    private val repositoryProjects = listOf(
        ":app", ":contract", ":core:api", ":core:api:ui", ":core:context", ":core:detection", ":core:baseline",
        ":core:correlation", ":core:policy", ":core:enforcement", ":core:alerts", ":core:recorder",
        ":core:store", ":quality", ":quality:tests", ":quality:static", ":dal:api", ":dal:registry",
        ":backend:qualcomm", ":backend:aosp", ":backend:iradio3", ":backend:samsung", ":backend:mediatek",
        ":backend:bridgeclient", ":bridge", ":oem:oplus", ":hook", ":net:downloader", ":profiles", ":replay",
        ":ui:design", ":ui:surface", ":ui:feature-onboarding", ":ui:feature-status", ":ui:feature-timeline",
        ":ui:feature-map", ":ui:feature-protect", ":ui:feature-incident", ":ui:feature-health",
        ":ui:feature-settings", ":ui:feature-research", ":hiddenapi-stubs", ":xposed-stubs", ":lint-rules",
    )
}
