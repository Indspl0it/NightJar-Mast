package dev.nightjar.mast.buildlogic.deps

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction

/**
 * Fails the build when a module breaks the module dependency rule or ships an HTTP client.
 * It has no outputs, so it always runs. It reads no Project at execution time, so it works with
 * the configuration cache.
 */
abstract class CheckModuleDependenciesTask : DefaultTask() {
    @get:Input
    abstract val modulePath: Property<String>

    /** Declared project dependencies, one `configuration|:target` entry each. */
    @get:Input
    abstract val declaredProjects: ListProperty<String>

    /** Resolved runtime classpaths. Empty for the downloader module, which may use an HTTP client. */
    @get:Internal
    abstract val runtimeGraphs: ListProperty<ResolvedComponentResult>

    @TaskAction
    fun check() {
        val module = modulePath.get()
        val declared = declaredProjects.get().map {
            ModuleDependencyRules.Declared(it.substringBefore('|'), it.substringAfter('|'))
        }
        val problems = ModuleDependencyRules.violations(module, declared).toMutableList()
        runtimeGraphs.get().forEach { root -> problems += bannedLibraries(module, root) }
        if (problems.isNotEmpty()) {
            throw GradleException(
                "Module dependency check failed for $module:\n" + problems.distinct().joinToString("\n") { "  - $it" },
            )
        }
    }

    /**
     * Banned HTTP client libraries reachable from [root]. The walk collects every edge of the graph
     * and stops at the downloader module: the app depends on it and so carries its client, which is
     * allowed. The edges let the rules check the one path on which the map module may carry OkHttp.
     */
    private fun bannedLibraries(module: String, root: ResolvedComponentResult): List<String> {
        val edges = linkedSetOf<ModuleDependencyRules.Edge>()
        val seen = hashSetOf<Any>()
        val pending = ArrayDeque<ResolvedComponentResult>().apply { add(root) }
        while (pending.isNotEmpty()) {
            val component = pending.removeFirst()
            val id = component.id
            if (!seen.add(id)) continue
            if (id is ProjectComponentIdentifier && id.projectPath == ModuleDependencyRules.DOWNLOADER) continue
            val from = nodeName(component)
            component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { dependency ->
                edges += ModuleDependencyRules.Edge(from, nodeName(dependency.selected))
                pending.add(dependency.selected)
            }
        }
        return ModuleDependencyRules.httpClientViolations(module, edges)
    }

    /** A project path, a library as `group:name`, or the display name of any other component. */
    private fun nodeName(component: ResolvedComponentResult): String = when (val id = component.id) {
        is ProjectComponentIdentifier -> id.projectPath
        is ModuleComponentIdentifier -> "${id.group}:${id.module}"
        else -> "other:${id.displayName}"
    }
}
