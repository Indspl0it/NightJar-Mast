package dev.nightjar.mast.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.FileTreeElement
import org.gradle.api.specs.Spec
import org.jlleitschuh.gradle.ktlint.KtlintExtension
import java.io.File
import java.io.Serializable

/**
 * `nightjar.detekt`: the static-analysis convention. It applies ktlint (version from the catalog,
 * style from `.editorconfig`) to every Kotlin source set and wires `ktlintCheck` into `check`.
 *
 * Detekt is not applied yet: no stable Detekt release runs on the project's AGP and JDK. When one
 * is pinned in the catalog, this plugin adds it, and `nightjarStaticChecks` picks up its `detekt`
 * task without further changes. Every base `nightjar.*` plugin applies this one.
 */
class StaticAnalysisConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply(PluginIds.KTLINT)
        val buildDirectory = layout.buildDirectory.get().asFile
        extensions.configure(KtlintExtension::class.java) {
            val ktlint = this
            ktlint.version.set(libs.versionOf("ktlint"))
            // Generated sources (Wire, KSP, Compose resources) live in the build folder.
            ktlint.filter { exclude(ExcludeUnder(buildDirectory)) }
        }
    }

    /** Excludes files under one folder. Serializable, so the configuration cache can store it. */
    private class ExcludeUnder(folder: File) : Spec<FileTreeElement>, Serializable {
        private val prefix: String = folder.absoluteFile.invariantSeparatorsPath.trimEnd('/') + "/"

        override fun isSatisfiedBy(element: FileTreeElement): Boolean =
            element.file.absoluteFile.invariantSeparatorsPath.startsWith(prefix)
    }
}
