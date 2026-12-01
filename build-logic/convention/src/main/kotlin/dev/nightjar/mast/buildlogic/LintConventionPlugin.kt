package dev.nightjar.mast.buildlogic

import com.android.build.api.dsl.Lint
import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * `nightjar.lint`: Android Lint with the custom NightJar rules from `:lint-rules` (module
 * dependency rule, colour-literal rule, HTTP-client placement rule).
 *
 * On an Android module it uses the Android plugin's Lint; on a JVM module it applies
 * `com.android.lint`. The rules are attached as `lintChecks(project(":lint-rules"))` once that
 * project has a build file; `:lint-rules` itself is not checked by its own rules.
 * Every base `nightjar.*` plugin applies this one.
 */
class LintConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        if (path == ModuleRules.LINT_RULES_PATH) return
        if (androidExtension == null) {
            pluginManager.apply(PluginIds.ANDROID_LINT)
            configureLintOptions(extensions.getByType(Lint::class.java))
        }
        val rules = rootProject.findProject(ModuleRules.LINT_RULES_PATH)
        if (rules != null && rules.buildFile.isFile) {
            dependencies.add("lintChecks", dependencies.project(mapOf("path" to ModuleRules.LINT_RULES_PATH)))
        }
    }
}
