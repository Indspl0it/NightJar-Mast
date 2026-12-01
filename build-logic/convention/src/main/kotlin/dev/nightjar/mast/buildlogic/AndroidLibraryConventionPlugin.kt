package dev.nightjar.mast.buildlogic

import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * `nightjar.android.library`: an Android library with Kotlin (built into AGP), the shared SDK
 * levels and JVM toolchain, unit-test libraries, Android Lint with the custom rules, and ktlint.
 * Namespace from [ModuleRules.namespaceFor].
 */
class AndroidLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply(PluginIds.ANDROID_LIBRARY)
        extensions.configure(LibraryExtension::class.java) {
            val android = this
            configureAndroidCommon(android)
        }
        configureKotlin()
        addUnitTestDependencies()
        forbidStubsAtRuntime()
        applyModuleConventions()
    }
}
