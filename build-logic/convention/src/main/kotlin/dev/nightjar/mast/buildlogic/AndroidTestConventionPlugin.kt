package dev.nightjar.mast.buildlogic

import com.android.build.api.dsl.TestExtension
import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * `nightjar.android.test`: a `com.android.test` module (`:quality:tests`) that instruments `:app`.
 * Self-instrumenting, so Macrobenchmark can drive the app; carries the `benchmark` build type to
 * match the app's, plus AndroidX Test, UIAutomator and Macrobenchmark.
 */
class AndroidTestConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply(PluginIds.ANDROID_TEST)
        extensions.configure(TestExtension::class.java) {
            val android = this
            configureAndroidCommon(android)
            android.targetProjectPath = ModuleRules.APP_PATH
            android.defaultConfig.targetSdk = libs.intVersionOf("androidTargetSdk")
            android.experimentalProperties["android.experimental.self-instrumenting"] = true
            android.buildTypes.maybeCreate(AndroidApplicationConventionPlugin.BENCHMARK).apply {
                isDebuggable = true
                signingConfig = android.signingConfigs.getByName("debug")
                matchingFallbacks += listOf("release")
            }
        }
        configureKotlin()
        with(dependencies) {
            add("implementation", libs.bundle("android-instrumented-test"))
            add("implementation", libs.library("androidx-test-uiautomator"))
            add("implementation", libs.library("androidx-benchmark-macro-junit4"))
        }
        forbidStubsAtRuntime()
        applyModuleConventions()
    }
}
