package dev.nightjar.mast.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * `nightjar.android.feature`: a `:ui:feature-*` screen module. Compose library plus Hilt, the
 * design system (`:ui:design`), the contracts screens compile against (`:core:api:ui`,
 * `:core:api`, `:contract`), navigation, lifecycle-aware state collection and Hilt view models.
 */
class AndroidFeatureConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply(PluginIds.NIGHTJAR_ANDROID_LIBRARY_COMPOSE)
        pluginManager.apply(PluginIds.NIGHTJAR_HILT)
        with(dependencies) {
            featureContractProjects.filter { it != path }.forEach { add("implementation", project(mapOf("path" to it))) }
            add("implementation", libs.bundle("lifecycle-compose"))
            add("implementation", libs.library("androidx-navigation-compose"))
            add("implementation", libs.library("androidx-hilt-navigation-compose"))
        }
    }

    companion object {
        /** Projects every feature module depends on. */
        val featureContractProjects: List<String> = listOf(":ui:design", ":core:api:ui", ":core:api", ":contract")
    }
}
