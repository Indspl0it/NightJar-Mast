// The nightjar.* convention plugins. Every module of the main build applies exactly one of them.
//
// Gradle plugins of AGP, Kotlin, KSP, Hilt, Wire and ktlint are compileOnly here: the root build
// puts them on one shared classpath (plugins { ... apply false }), and the convention plugins apply
// them by id. The functional tests add them to the plugin-under-test classpath instead.

import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    `kotlin-dsl`
}

// The root build resolves nightjar.root by this coordinate: "nightjar.build-logic:convention".
group = "nightjar.build-logic"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
}

// Gradle plugins the convention plugins apply. compileOnly for the plugin itself (the main build
// provides them at runtime) and runtime for the functional tests' plugin-under-test classpath.
val appliedGradlePlugins: Configuration = configurations.create("appliedGradlePlugins") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    listOf(
        libs.android.gradle.plugin,
        libs.kotlin.gradle.plugin,
        libs.compose.compiler.gradle.plugin,
        libs.ksp.gradle.plugin,
        libs.hilt.gradle.plugin,
        libs.wire.gradle.plugin,
        libs.ktlint.gradle.plugin,
    ).forEach {
        compileOnly(it)
        appliedGradlePlugins(it)
    }

    testImplementation(libs.junit4)
    testImplementation(libs.truth)
}

testing {
    suites {
        named<JvmTestSuite>("test") {
            useJUnit(libs.versions.junit4)
        }
        register<JvmTestSuite>("functionalTest") {
            useJUnit(libs.versions.junit4)
            dependencies {
                implementation(project())
                implementation(gradleTestKit())
                implementation(libs.truth)
            }
            targets.configureEach {
                testTask.configure {
                    // Throwaway sample projects build real Android modules: give them the
                    // repository's version catalog and .editorconfig, an Android SDK and the
                    // shared Gradle cache. Paths go through a provider whose machine-specific
                    // parts are @Internal, so the task stays cacheable across worktrees.
                    jvmArgumentProviders += objects.newInstance<SampleEnvironment>().apply {
                        catalog.set(rootDir.resolve("../gradle/libs.versions.toml"))
                        editorConfig.set(rootDir.resolve("../.editorconfig"))
                        workDir.set(layout.buildDirectory.dir("functional-samples").get().asFile.absolutePath)
                        gradleUserHome.set(gradle.gradleUserHomeDir.absolutePath)
                        sdkDirectory()?.let { androidSdk.set(it) }
                    }
                    // The nested builds are slow; one at a time keeps memory use predictable.
                    maxParallelForks = 1
                    testLogging {
                        events("passed", "failed", "skipped")
                        showStandardStreams = false
                        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                    }
                }
            }
        }
    }
}

/** The Android SDK for the functional tests: ANDROID_HOME, ANDROID_SDK_ROOT, local.properties, or the default location. */
fun sdkDirectory(): String? {
    val fromEnv = listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")
        .mapNotNull { providers.environmentVariable(it).orNull }
        .firstOrNull { it.isNotBlank() }
    if (fromEnv != null) return fromEnv
    val localProperties = rootDir.resolve("../local.properties")
    if (localProperties.isFile) {
        val props = Properties()
        localProperties.inputStream().use { props.load(it) }
        props.getProperty("sdk.dir")?.let { return it }
    }
    val defaults = listOfNotNull(
        providers.environmentVariable("LOCALAPPDATA").orNull?.let { "$it/Android/Sdk" },
        providers.systemProperty("user.home").orNull?.let { "$it/Library/Android/sdk" },
        providers.systemProperty("user.home").orNull?.let { "$it/Android/Sdk" },
    )
    return defaults.firstOrNull { file(it).isDirectory }
}

gradlePlugin {
    testSourceSets(sourceSets["functionalTest"])
    plugins {
        fun plugin(name: String, id: Provider<PluginDependency>, implementation: String) {
            register(name) {
                this.id = id.get().pluginId
                implementationClass = "dev.nightjar.mast.buildlogic.$implementation"
            }
        }
        plugin("root", libs.plugins.nightjar.root, "NightjarRootPlugin")
        plugin("androidApplication", libs.plugins.nightjar.android.application, "AndroidApplicationConventionPlugin")
        plugin("androidLibrary", libs.plugins.nightjar.android.library.asProvider(), "AndroidLibraryConventionPlugin")
        plugin("androidLibraryCompose", libs.plugins.nightjar.android.library.compose, "AndroidLibraryComposeConventionPlugin")
        plugin("androidFeature", libs.plugins.nightjar.android.feature, "AndroidFeatureConventionPlugin")
        plugin("androidTest", libs.plugins.nightjar.android.test, "AndroidTestConventionPlugin")
        plugin("jvmLibrary", libs.plugins.nightjar.jvm.library, "JvmLibraryConventionPlugin")
        plugin("jvmApplication", libs.plugins.nightjar.jvm.application, "JvmApplicationConventionPlugin")
        plugin("hilt", libs.plugins.nightjar.hilt, "HiltConventionPlugin")
        plugin("wire", libs.plugins.nightjar.wire, "WireConventionPlugin")
        plugin("compileOnlyStubs", libs.plugins.nightjar.compileonly.stubs, "CompileOnlyStubsConventionPlugin")
        plugin("lint", libs.plugins.nightjar.lint, "LintConventionPlugin")
        plugin("detekt", libs.plugins.nightjar.detekt, "StaticAnalysisConventionPlugin")
    }
}

// The plugin-under-test metadata lists absolute classpath paths, which differ per worktree. Its
// real content is covered elsewhere: the plugin classes through implementation(project()) and the
// applied Gradle plugins through the catalog input. Ignoring it keeps the cache key portable.
normalization {
    runtimeClasspath {
        ignore("plugin-under-test-metadata.properties")
    }
}

// Functional tests see the applied Gradle plugins at runtime, as the main build provides them.
tasks.named<PluginUnderTestMetadata>("pluginUnderTestMetadata") {
    pluginClasspath.from(appliedGradlePlugins)
}

tasks.named("check") {
    dependsOn(testing.suites.named("functionalTest"))
}

/**
 * System properties for the functional tests. The catalog and .editorconfig are inputs by content
 * only; the work folder, Gradle user home and SDK location are machine-specific and @Internal.
 */
abstract class SampleEnvironment : CommandLineArgumentProvider {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val catalog: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val editorConfig: RegularFileProperty

    @get:Internal
    abstract val workDir: Property<String>

    @get:Internal
    abstract val gradleUserHome: Property<String>

    @get:Internal
    abstract val androidSdk: Property<String>

    override fun asArguments(): Iterable<String> = listOfNotNull(
        "-Dnightjar.catalog=${catalog.get().asFile.absolutePath}",
        "-Dnightjar.workDir=${workDir.get()}",
        "-Dnightjar.gradleUserHome=${gradleUserHome.get()}",
        androidSdk.orNull?.let { "-Dnightjar.androidSdk=$it" },
    )
}
