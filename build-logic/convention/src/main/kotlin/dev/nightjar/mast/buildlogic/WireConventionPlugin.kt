package dev.nightjar.mast.buildlogic

import com.squareup.wire.gradle.WireExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

/**
 * `nightjar.wire`: Kotlin code generated from `src/main/proto` with Wire, plus the Wire runtime as
 * an `api` dependency. Applied alone, it first applies `nightjar.jvm.library` (protobuf contracts
 * are plain Kotlin); on an Android module apply the Android plugin first.
 */
class WireConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        if (androidExtension == null && !isKotlinJvm) {
            pluginManager.apply(PluginIds.NIGHTJAR_JVM_LIBRARY)
        }
        pluginManager.apply(PluginIds.WIRE)
        extensions.configure(WireExtension::class.java) {
            val wire = this
            wire.kotlin {}
        }
        dependencies.add("api", libs.library("wire-runtime"))
        // Wire writes `!!` on lists that are already non-null. The generated code cannot change, so
        // this one warning is off in Wire modules; every other warning still fails the CI build.
        tasks.withType(KotlinCompilationTask::class.java).configureEach {
            val task = this
            task.compilerOptions.freeCompilerArgs.add(GENERATED_CODE_WARNING_OFF)
        }
    }

    private companion object {
        const val GENERATED_CODE_WARNING_OFF = "-Xwarning-level=UNNECESSARY_NOT_NULL_ASSERTION:disabled"
    }
}
