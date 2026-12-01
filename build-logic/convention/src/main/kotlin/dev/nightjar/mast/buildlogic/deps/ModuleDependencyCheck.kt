package dev.nightjar.mast.buildlogic.deps

import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency

/**
 * Registers `checkModuleDependencies` on every module: the module dependency rule (which module may
 * depend on which, see [ModuleDependencyRules]) and the HTTP client classpath rule.
 *
 * Called for every module (from each base `nightjar.*` plugin) and the root project (from
 * `nightjar.root`). The root call does nothing: the root aggregate task of the same name runs the
 * task of every module.
 */
internal fun Project.applyModuleDependencyCheck() {
    if (this == rootProject) return
    val module = this
    tasks.register("checkModuleDependencies", CheckModuleDependenciesTask::class.java) {
        val task = this
        task.group = "nightjar"
        task.description = "Checks the dependencies of ${module.path} against the module dependency rule."
        task.modulePath.set(module.path)
        task.declaredProjects.set(
            module.provider {
                module.configurations.flatMap { configuration ->
                    configuration.dependencies.filterIsInstance<ProjectDependency>().map { "${configuration.name}|${it.path}" }
                }
            },
        )
        if (module.path != ModuleDependencyRules.DOWNLOADER) {
            module.configurations.configureEach {
                val configuration = this
                if (configuration.isCanBeResolved && ModuleDependencyRules.isShippedRuntimeClasspath(configuration.name)) {
                    task.runtimeGraphs.add(configuration.incoming.resolutionResult.rootComponent)
                }
            }
        }
    }
}
