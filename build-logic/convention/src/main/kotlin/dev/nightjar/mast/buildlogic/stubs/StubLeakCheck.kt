package dev.nightjar.mast.buildlogic.stubs

import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import dev.nightjar.mast.buildlogic.ModuleRules
import org.gradle.api.Project

internal const val CHECK_NO_STUBS_IN_APK = "checkNoStubsInApk"
private const val STATIC_CHECKS = "nightjarStaticChecks"
private const val APPLICATION_PLUGIN = "com.android.application"

/**
 * The check that compile-only stub classes never reach an APK.
 *
 * Called for every module (from each base `nightjar.*` plugin) and the root project (from `nightjar.root`).
 * An application module gets the task `checkNoStubsInApk`, which runs one scan task per release variant
 * (`checkReleaseNoStubsInApk`). Each one scans the `classes*.dex` files of the variant APK for classes
 * in the packages of every `*-stubs` project. The root project makes
 * `nightjarStaticChecks` depend on the umbrella task in every module that registers it.
 */
internal fun Project.applyStubLeakCheck() {
    if (this == rootProject) {
        wireIntoStaticChecks()
        return
    }
    pluginManager.withPlugin(APPLICATION_PLUGIN) { registerCheck() }
}

private fun Project.registerCheck() {
    val umbrella = tasks.register(CHECK_NO_STUBS_IN_APK) {
        val task = this
        task.group = "verification"
        task.description = "Fails when a release APK holds a class from a stub module."
    }
    val components = extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
    components.onVariants(components.selector().withBuildType("release")) { variant ->
        val stubSources = rootProject.subprojects
            .filter { ModuleRules.isStubsProject(it.path) }
            .map { stub ->
                stub.layout.projectDirectory.dir("src/main").asFileTree.matching { include("**/*.java", "**/*.kt") }
            }
        val variantCheck = tasks.register(
            "check${variant.name.replaceFirstChar { it.uppercase() }}NoStubsInApk",
            CheckNoStubsInApk::class.java,
        ) {
            val task = this
            task.group = "verification"
            task.description = "Fails when the ${variant.name} APK holds a class from a stub module."
            task.apks.from(variant.artifacts.get(SingleArtifact.APK))
            task.stubSources.from(stubSources)
            task.report.set(layout.buildDirectory.file("nightjar/stub-leak-check-${variant.name}.txt"))
        }
        umbrella.configure { dependsOn(variantCheck) }
    }
}

private fun Project.wireIntoStaticChecks() {
    tasks.named(STATIC_CHECKS) {
        dependsOn(
            provider {
                subprojects.sortedBy { it.path }
                    .filter { CHECK_NO_STUBS_IN_APK in it.tasks.names }
                    .map { it.tasks.named(CHECK_NO_STUBS_IN_APK) }
            },
        )
    }
}
