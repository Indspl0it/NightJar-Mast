package dev.nightjar.mast.buildlogic

import com.android.build.api.dsl.CommonExtension
import com.android.build.api.dsl.Lint
import org.gradle.api.GradleException
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion
import dev.nightjar.mast.buildlogic.deps.applyModuleDependencyCheck
import dev.nightjar.mast.buildlogic.repro.applyReproducibleBuilds
import dev.nightjar.mast.buildlogic.stubs.applyStubLeakCheck
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

/** Plugin ids the conventions apply. Versions come from the root build's shared classpath. */
internal object PluginIds {
    const val ANDROID_APPLICATION = "com.android.application"
    const val ANDROID_LIBRARY = "com.android.library"
    const val ANDROID_TEST = "com.android.test"
    const val ANDROID_LINT = "com.android.lint"
    const val KOTLIN_JVM = "org.jetbrains.kotlin.jvm"
    const val KOTLIN_COMPOSE = "org.jetbrains.kotlin.plugin.compose"
    const val KSP = "com.google.devtools.ksp"
    const val HILT = "com.google.dagger.hilt.android"
    const val WIRE = "com.squareup.wire"
    const val KTLINT = "org.jlleitschuh.gradle.ktlint"

    const val NIGHTJAR_ANDROID_LIBRARY = "nightjar.android.library"
    const val NIGHTJAR_ANDROID_LIBRARY_COMPOSE = "nightjar.android.library.compose"
    const val NIGHTJAR_JVM_LIBRARY = "nightjar.jvm.library"
    const val NIGHTJAR_JVM_APPLICATION = "nightjar.jvm.application"
    const val NIGHTJAR_HILT = "nightjar.hilt"
    const val NIGHTJAR_LINT = "nightjar.lint"
    const val NIGHTJAR_DETEKT = "nightjar.detekt"
}

/** The Android extension of this module, if an Android plugin is applied. */
internal val Project.androidExtension: CommonExtension?
    get() = extensions.findByType(CommonExtension::class.java)

internal val Project.isKotlinJvm: Boolean
    get() = pluginManager.hasPlugin(PluginIds.KOTLIN_JVM)

/** True once a JVM `nightjar.*` base plugin (library, application) is applied. */
internal val Project.hasNightjarJvmBase: Boolean
    get() = pluginManager.hasPlugin(PluginIds.NIGHTJAR_JVM_LIBRARY) || pluginManager.hasPlugin(PluginIds.NIGHTJAR_JVM_APPLICATION)

internal val Project.jvmToolchainVersion: Int
    get() = libs.intVersionOf("jvmToolchain")

/**
 * Kotlin settings shared by every module: JVM toolchain from the catalog, explicit API mode for the
 * frozen API modules, and warnings as errors in CI only.
 */
internal fun Project.configureKotlin() {
    val toolchain = jvmToolchainVersion
    extensions.configure(KotlinProjectExtension::class.java) {
        val kotlin = this
        kotlin.jvmToolchain(toolchain)
        if (path in ModuleRules.explicitApiModules) {
            kotlin.explicitApi()
        }
    }
    extensions.findByType(JavaPluginExtension::class.java)?.toolchain {
        languageVersion.set(JavaLanguageVersion.of(toolchain))
    }
    val warningsAsErrors = providers.environmentVariable("CI").orElse("")
        .zip(providers.gradleProperty(ModuleRules.CI_PROPERTY).orElse("")) { env, property ->
            ModuleRules.warningsAsErrors(env, property)
        }
    tasks.withType(KotlinCompilationTask::class.java).configureEach {
        val task = this
        task.compilerOptions.allWarningsAsErrors.set(warningsAsErrors)
    }
}

/** Android settings shared by application, library and test modules. */
internal fun Project.configureAndroidCommon(android: CommonExtension) {
    val toolchain = JavaVersion.toVersion(jvmToolchainVersion)
    android.namespace = ModuleRules.namespaceFor(path)
    val compileSdk = ModuleRules.apiLevel(libs.versionOf("androidCompileSdk"))
    android.compileSdk = compileSdk.major
    compileSdk.minor?.let { android.compileSdkMinor = it }
    android.buildToolsVersion = libs.versionOf("androidBuildTools")
    android.defaultConfig.minSdk = libs.intVersionOf("androidMinSdk")
    android.defaultConfig.testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    android.compileOptions.sourceCompatibility = toolchain
    android.compileOptions.targetCompatibility = toolchain
    android.testOptions.unitTests.isIncludeAndroidResources = true
    android.testOptions.unitTests.isReturnDefaultValues = true
    configureLintOptions(android.lint)
    keepNoTestsGuardForRealTests()
    openJavaNioForRobolectric()
}

/**
 * Robolectric reads `DirectByteBuffer.address()` by reflection when Android code asks for a
 * non-movable array, for example when Compose iterates a Path for PathEasing. Since Java 17 the
 * java.base module refuses that reflection unless the test JVM opens java.nio, and the test then
 * fails with InaccessibleObjectException or "Error invoking address method".
 */
private fun Project.openJavaNioForRobolectric() {
    tasks.withType(Test::class.java).configureEach {
        jvmArgs("--add-opens=java.base/java.nio=ALL-UNNAMED")
    }
}

/**
 * With Android resources in unit tests (needed by Robolectric and screenshot tests), every Android
 * module's unit-test classpath holds generated R classes, so Gradle's "no tests discovered" guard
 * fails modules that have no tests yet. The guard stays on for every module that has test sources
 * under src/test and is off only while that folder is empty.
 */
private fun Project.keepNoTestsGuardForRealTests() {
    val testSources = layout.projectDirectory.dir("src/test").asFileTree
    tasks.withType(Test::class.java).configureEach {
        failOnNoDiscoveredTests.set(testSources.elements.map { it.isNotEmpty() })
    }
}

/** Android Lint options shared by Android and JVM modules. Errors fail the build; reports (HTML, XML, SARIF) are always written. */
internal fun configureLintOptions(lint: Lint) {
    lint.abortOnError = true
    lint.checkReleaseBuilds = false
    // The app text is English. Translations are optional and may be partial, so a string with no
    // translation is reported but does not fail the build.
    lint.informational += "MissingTranslation"
}

/** Unit-test libraries every code module gets: JUnit 4, kotlin.test, coroutines test, Turbine, Truth. */
internal fun Project.addUnitTestDependencies() {
    dependencies.add("testImplementation", libs.bundle("unit-test"))
}

/**
 * Applies what every module carries, whatever its base plugin: static analysis, Android Lint, and
 * the module hooks owned by later build tasks (module dependency check, stub leak check,
 * reproducible builds). Each base `nightjar.*` plugin calls this exactly once.
 */
internal fun Project.applyModuleConventions() {
    pluginManager.apply(PluginIds.NIGHTJAR_LINT)
    pluginManager.apply(PluginIds.NIGHTJAR_DETEKT)
    runHook(Hooks.MODULE_DEPENDENCY_CHECK) { applyModuleDependencyCheck() }
    runHook(Hooks.STUB_LEAK_CHECK) { applyStubLeakCheck() }
    runHook(Hooks.REPRODUCIBLE_BUILDS) { applyReproducibleBuilds() }
}

/** Names of the build hooks, recorded per project so tests can prove each one is called. */
internal object Hooks {
    const val MODULE_DEPENDENCY_CHECK = "moduleDependencyCheck"
    const val STUB_LEAK_CHECK = "stubLeakCheck"
    const val REPRODUCIBLE_BUILDS = "reproducibleBuilds"
    const val DATA_SIGNING = "dataSigning"
    const val APK_SIGNING = "apkSigning"

    /** Extra property holding the comma-separated hooks called for a project, in call order. */
    const val EXTRA_PROPERTY = "nightjar.hooks"
}

/** Calls one hook and records its name on the project (extra property [Hooks.EXTRA_PROPERTY]). */
internal fun Project.runHook(name: String, hook: Project.() -> Unit) {
    val extra = extensions.extraProperties
    val called = if (extra.has(Hooks.EXTRA_PROPERTY)) extra.get(Hooks.EXTRA_PROPERTY).toString() else ""
    extra.set(Hooks.EXTRA_PROPERTY, if (called.isEmpty()) name else "$called,$name")
    hook()
}

/**
 * Fails the build when a compile-only stub project is declared on a runtime configuration.
 * Stub classes stand in for classes the device provides; packaging them would shadow the real ones.
 */
internal fun Project.forbidStubsAtRuntime() {
    val consumer = path
    configurations.configureEach {
        val configuration = this
        if (!ModuleRules.isRuntimeDeclaration(configuration.name)) return@configureEach
        configuration.dependencies.configureEach {
            val dependency = this
            if (dependency is ProjectDependency && ModuleRules.isStubsProject(dependency.path)) {
                throw GradleException(
                    "$consumer declares stub project ${dependency.path} on \"${configuration.name}\". " +
                        "Stub projects are compile-only: use compileOnly(project(\"${dependency.path}\")).",
                )
            }
        }
    }
}
