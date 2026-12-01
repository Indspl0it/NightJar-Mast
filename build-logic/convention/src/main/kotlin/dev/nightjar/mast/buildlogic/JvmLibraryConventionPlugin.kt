package dev.nightjar.mast.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * `nightjar.jvm.library`: a pure Kotlin/JVM library (`java-library` + Kotlin JVM) with the shared
 * JVM toolchain, unit-test libraries, Android Lint (custom rules) and ktlint.
 */
class JvmLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply("java-library")
        configureJvmModule()
    }
}

/** Kotlin JVM settings shared by JVM libraries and applications. */
internal fun Project.configureJvmModule() {
    pluginManager.apply(PluginIds.KOTLIN_JVM)
    configureKotlin()
    addUnitTestDependencies()
    forbidStubsAtRuntime()
    applyModuleConventions()
}
