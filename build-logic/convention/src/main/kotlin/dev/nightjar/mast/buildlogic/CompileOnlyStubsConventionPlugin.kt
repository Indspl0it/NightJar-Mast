package dev.nightjar.mast.buildlogic

import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * `nightjar.compileonly.stubs`: a stub module (`:hiddenapi-stubs`, `:xposed-stubs`) that declares
 * signatures of classes the device provides at runtime (hidden Android APIs, the Xposed API).
 *
 * It is an Android library compiled against the platform, with Java and Kotlin sources. Consumers
 * declare it with `compileOnly(project(...))`; every other `nightjar.*` plugin fails the build if
 * a stub project appears on a runtime configuration, so stub classes never reach an APK.
 * The project name must end in `-stubs`.
 */
class CompileOnlyStubsConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        if (!ModuleRules.isStubsProject(path)) {
            throw GradleException("nightjar.compileonly.stubs is for stub projects; the name of $path must end in \"-stubs\".")
        }
        pluginManager.apply(PluginIds.ANDROID_LIBRARY)
        extensions.configure(LibraryExtension::class.java) {
            val android = this
            configureAndroidCommon(android)
        }
        configureKotlin()
        applyModuleConventions()
    }
}
