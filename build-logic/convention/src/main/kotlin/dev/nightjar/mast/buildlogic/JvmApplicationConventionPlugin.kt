package dev.nightjar.mast.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.plugins.JavaApplication

/**
 * `nightjar.jvm.application`: a Kotlin/JVM command-line tool (the `:replay` CLI). Main class by
 * convention `dev.nightjar.mast.<module path>.MainKt`; a module may set another in `application`.
 */
class JvmApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply("application")
        configureJvmModule()
        extensions.configure(JavaApplication::class.java) {
            val application = this
            application.mainClass.convention("${ModuleRules.packageFor(path)}.MainKt")
        }
    }
}
