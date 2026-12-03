package dev.nightjar.mast.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * `nightjar.android.library.compose`: `nightjar.android.library` plus Jetpack Compose (compiler
 * plugin, Compose BOM, UI and Material 3, tooling in debug, screenshot-test libraries in unit tests).
 */
class AndroidLibraryComposeConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply(PluginIds.NIGHTJAR_ANDROID_LIBRARY)
        configureCompose()
    }
}

/** Compose compiler, build feature and libraries, for libraries and the application alike. */
internal fun Project.configureCompose() {
    pluginManager.apply(PluginIds.KOTLIN_COMPOSE)
    val android = androidExtension ?: error("Compose needs an Android plugin applied first in $path.")
    android.buildFeatures.compose = true
    val bom = libs.library("androidx-compose-bom")
    with(dependencies) {
        add("implementation", platform(bom))
        add("implementation", libs.bundle("compose-ui"))
        add("debugImplementation", libs.library("androidx-compose-ui-tooling"))
        add("testImplementation", platform(bom))
        add("testImplementation", libs.bundle("screenshot-test"))
        add("androidTestImplementation", platform(bom))
        add("androidTestImplementation", libs.library("androidx-compose-ui-test-junit4"))
        add("debugImplementation", libs.library("androidx-compose-ui-test-manifest"))
    }
}
