package dev.nightjar.mast.buildlogic

import dev.nightjar.mast.buildlogic.datasign.applyDataSigning
import dev.nightjar.mast.buildlogic.deps.applyModuleDependencyCheck
import dev.nightjar.mast.buildlogic.repro.applyReproducibleBuilds
import dev.nightjar.mast.buildlogic.signing.applyApkSigning
import dev.nightjar.mast.buildlogic.stubs.applyStubLeakCheck
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.plugins.BasePlugin
import org.gradle.api.tasks.TaskProvider

/**
 * `nightjar.root`: applied by the root build only. Registers the aggregate tasks listed in
 * [ModuleRules.aggregates] (`nightjarUnit`, `nightjarLint`, `nightjarReplay`, `nightjarScreenshot`,
 * `nightjarProfileLint`, `nightjarStaticChecks`, `checkModuleDependencies`). Each one depends on
 * the matching task of every module that registers one, found when the task graph is built, so
 * modules never edit a shared list. With no such module, an aggregate does nothing and passes.
 *
 * It also calls the root side of every build hook (module dependency check, stub leak check,
 * reproducible builds, data signing, APK signing). The root `check` also runs the tests of the
 * build-logic included build.
 */
class NightjarRootPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        if (this != rootProject) {
            throw GradleException("nightjar.root belongs in the root build script only, not in $path.")
        }
        pluginManager.apply(BasePlugin::class.java)
        ModuleRules.aggregates.forEach { aggregate ->
            tasks.register(aggregate.name) {
                val task = this
                task.group = GROUP
                task.description = aggregate.description
                task.dependsOn(provider { memberTasks(aggregate) })
            }
        }
        runHook(Hooks.MODULE_DEPENDENCY_CHECK) { applyModuleDependencyCheck() }
        runHook(Hooks.STUB_LEAK_CHECK) { applyStubLeakCheck() }
        runHook(Hooks.REPRODUCIBLE_BUILDS) { applyReproducibleBuilds() }
        runHook(Hooks.DATA_SIGNING) { applyDataSigning() }
        runHook(Hooks.APK_SIGNING) { applyApkSigning() }
        gradle.includedBuilds.firstOrNull { it.name == BUILD_LOGIC }?.let { buildLogic ->
            tasks.named("check") { dependsOn(buildLogic.task(":convention:check")) }
        }
    }

    private fun Project.memberTasks(aggregate: ModuleRules.Aggregate): List<TaskProvider<Task>> =
        subprojects.sortedBy { it.path }.flatMap { module ->
            aggregate.tasksOf(module.path, module.tasks.names).map { module.tasks.named(it) }
        }

    companion object {
        const val GROUP: String = "nightjar"
        private const val BUILD_LOGIC = "build-logic"
    }
}
