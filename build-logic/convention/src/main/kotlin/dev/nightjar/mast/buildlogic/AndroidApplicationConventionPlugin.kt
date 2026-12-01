package dev.nightjar.mast.buildlogic

import com.android.build.api.dsl.ApplicationExtension
import dev.nightjar.mast.buildlogic.datasign.applyDataSigning
import dev.nightjar.mast.buildlogic.signing.applyApkSigning
import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * `nightjar.android.application`: the `:app` shell. Application id `dev.nightjar.mast`, minSdk and
 * targetSdk from the catalog, Compose, Hilt, and the build types `debug`, `release` and
 * `benchmark` (release-like, signed with the debug key, falls back to `release` in libraries).
 */
class AndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply(PluginIds.ANDROID_APPLICATION)
        extensions.configure(ApplicationExtension::class.java) {
            val android = this
            configureAndroidCommon(android)
            android.defaultConfig.applicationId = ModuleRules.APPLICATION_ID
            android.defaultConfig.targetSdk = libs.intVersionOf("androidTargetSdk")
            android.buildFeatures.buildConfig = true
            val release = android.buildTypes.getByName("release")
            android.buildTypes.maybeCreate(BENCHMARK).apply {
                initWith(release)
                signingConfig = android.signingConfigs.getByName("debug")
                matchingFallbacks += listOf("release")
                isDebuggable = false
            }
        }
        configureKotlin()
        configureCompose()
        pluginManager.apply(PluginIds.NIGHTJAR_HILT)
        addUnitTestDependencies()
        forbidStubsAtRuntime()
        applyModuleConventions()
        runHook(Hooks.DATA_SIGNING) { applyDataSigning() }
        runHook(Hooks.APK_SIGNING) { applyApkSigning() }
    }

    companion object {
        /** Release-like build type for Macrobenchmark and baseline profiles. */
        const val BENCHMARK: String = "benchmark"
    }
}
