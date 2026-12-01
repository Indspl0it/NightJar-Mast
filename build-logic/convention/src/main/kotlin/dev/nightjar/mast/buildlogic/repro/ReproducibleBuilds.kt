package dev.nightjar.mast.buildlogic.repro

import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.Project
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import java.io.File

/**
 * Reproducible-build settings.
 *
 * Every module: archives (jar, zip, aar) keep no file timestamps and use a fixed entry order.
 * The application module: no VCS info and no dependency metadata in the APK (both vary per build
 * or per checkout). With the property [BUILD_ROOT_PROPERTY], every project writes its build output
 * under that folder, so two builds of one checkout can run side by side.
 *
 * The root project: task `verifyReproducible` (see [VerifyReproducibleTask]).
 *
 * The build folder is redirected when this runs, at the end of each base plugin. That is early
 * enough: `layout.buildDirectory` is a lazy property, and the Android and Kotlin plugins read it
 * only when a task needs it. A build script can still override it afterwards.
 *
 * Called for every module (from each base `nightjar.*` plugin) and the root project (from `nightjar.root`).
 */
internal fun Project.applyReproducibleBuilds() {
    redirectBuildDirectory()
    tasks.withType(AbstractArchiveTask::class.java).configureEach {
        val archive = this
        archive.isPreserveFileTimestamps = false
        archive.isReproducibleFileOrder = true
    }
    pluginManager.withPlugin("com.android.application") {
        extensions.configure(ApplicationExtension::class.java) {
            val android = this
            android.dependenciesInfo.includeInApk = false
            android.dependenciesInfo.includeInBundle = false
            android.buildTypes.configureEach {
                val buildType = this
                buildType.vcsInfo.include = false
            }
        }
    }
    if (this == rootProject) registerVerifyReproducible()
}

/**
 * Gradle property: folder that holds the build output of every project (one sub-folder per project).
 * Public so the functional tests, a separate compilation, can pass it.
 */
const val BUILD_ROOT_PROPERTY: String = "nightjar.buildRoot"

private fun Project.redirectBuildDirectory() {
    val root = providers.gradleProperty(BUILD_ROOT_PROPERTY).orNull?.takeIf { it.isNotBlank() } ?: return
    layout.buildDirectory.set(File(root).resolve(buildFolderName(path)))
}

/** Folder name of a project path inside the build root: the root project is "_root", ":core:api" is "core.api". */
internal fun buildFolderName(projectPath: String): String =
    projectPath.removePrefix(":").replace(':', '.').ifEmpty { "_root" }
