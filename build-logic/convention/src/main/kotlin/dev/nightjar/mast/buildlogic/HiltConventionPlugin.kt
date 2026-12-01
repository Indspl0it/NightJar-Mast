package dev.nightjar.mast.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * `nightjar.hilt`: Hilt dependency injection with KSP.
 *
 * On an Android module it applies the Hilt Gradle plugin and adds `hilt-android`. The
 * Android-based `nightjar.*` plugins (application, feature) apply it this way.
 *
 * Applied alone, it first applies `nightjar.android.library`, so a module still names exactly
 * one `nightjar.*` plugin.
 *
 * The JVM branch (`hilt-core`, no Hilt Gradle plugin) is for a pure Kotlin/JVM module whose only
 * convention plugin is `nightjar.hilt`: it declares `id("org.jetbrains.kotlin.jvm")` (no version,
 * it comes from the root build) before `id("nightjar.hilt")`, and gets `nightjar.jvm.library`
 * conventions applied for it.
 *
 * Hilt test support is not added here: running the Hilt processor on a test source set without
 * tests makes Gradle fail the test task ("no tests discovered"). A module with Hilt tests adds
 * `testImplementation(libs.hilt.android.testing)` and `kspTest(libs.hilt.compiler)` itself.
 */
class HiltConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        if (androidExtension == null && !isKotlinJvm) {
            pluginManager.apply(PluginIds.NIGHTJAR_ANDROID_LIBRARY)
        }
        if (isKotlinJvm && !hasNightjarJvmBase) {
            // Plain Kotlin/JVM plus nightjar.hilt: give it the shared JVM conventions too.
            pluginManager.apply(PluginIds.NIGHTJAR_JVM_LIBRARY)
        }
        pluginManager.apply(PluginIds.KSP)
        with(dependencies) {
            if (androidExtension != null) {
                pluginManager.apply(PluginIds.HILT)
                add("implementation", libs.library("hilt-android"))
            } else {
                add("implementation", libs.library("hilt-core"))
            }
            add("ksp", libs.library("hilt-compiler"))
        }
    }
}
