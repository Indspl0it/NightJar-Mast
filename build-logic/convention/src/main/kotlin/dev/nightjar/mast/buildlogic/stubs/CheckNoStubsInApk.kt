package dev.nightjar.mast.buildlogic.stubs

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Fails when a release APK defines a class from a stub module. Stub classes stand in for classes
 * the device provides, so none may ship. The stub packages come from the stub module sources.
 */
@CacheableTask
abstract class CheckNoStubsInApk : DefaultTask() {
    /**
     * The folder holding the release APK (the APK artifact is a folder). Its files are listed,
     * and files that are not `.apk` are ignored.
     */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val apks: ConfigurableFileCollection

    /** The Java and Kotlin sources of every stub module. Only their package lines matter. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val stubSources: ConfigurableFileCollection

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val prefixes = StubLeakScanner.prefixes(
            stubSources.files.mapNotNull { StubLeakScanner.packageOf(it.readText()) },
        )
        val apkFiles = apks.asFileTree.files.filter { it.isFile && it.extension == "apk" }.sortedBy { it.path }
        if (apkFiles.isEmpty()) {
            throw GradleException("checkNoStubsInApk found no APK to scan. Build the release APK first.")
        }
        val leaks = apkFiles.flatMap { apk ->
            StubLeakScanner.leaksInApk(apk, prefixes).map { "${apk.name} $it" }
        }
        if (leaks.isNotEmpty()) {
            val shown = leaks.take(MAX_LISTED).joinToString("\n") { "  $it" }
            val more = if (leaks.size > MAX_LISTED) "\n  and ${leaks.size - MAX_LISTED} more" else ""
            throw GradleException(
                "The release APK holds ${leaks.size} stub class(es):\n$shown$more\n" +
                    "Stub projects are compile-only: use compileOnly(project(...)) and never implementation(...).",
            )
        }
        val file = report.get().asFile
        file.parentFile.mkdirs()
        file.writeText("Scanned ${apkFiles.size} APK(s) for ${prefixes.size} stub package(s). No stub class found.\n")
    }

    private companion object {
        const val MAX_LISTED = 20
    }
}
