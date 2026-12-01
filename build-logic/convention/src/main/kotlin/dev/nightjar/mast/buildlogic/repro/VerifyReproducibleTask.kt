package dev.nightjar.mast.buildlogic.repro

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.options.Option
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.inject.Inject

internal fun Project.registerVerifyReproducible() {
    tasks.register("verifyReproducible", VerifyReproducibleTask::class.java) {
        val task = this
        task.group = "nightjar"
        task.description = "Builds the unsigned release APK twice in separate output folders and fails if the APKs differ."
        task.wrapper.set(layout.projectDirectory.file(if (isWindows()) "gradlew.bat" else "gradlew"))
        task.workDirectory.set(layout.projectDirectory)
        task.outputRoot.set(layout.buildDirectory.dir("verify-reproducible"))
        task.epoch.set(providers.sourceDateEpoch(layout.projectDirectory.asFile))
    }
}

private fun isWindows(): Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

/**
 * Runs the same Gradle build twice, each with its own output folder, and compares every APK
 * the two runs produce. The build time is fixed by `SOURCE_DATE_EPOCH`. A difference fails the
 * task and names the first differing archive entries.
 *
 * Each run gets its own project cache folder and no configuration cache, so the two nested
 * builds do not wait for each other's locks. `SOURCE_DATE_EPOCH` is passed to the nested builds
 * only. The settings in [applyReproducibleBuilds] (no file timestamps, fixed entry order, no VCS
 * info, no dependency metadata) carry the determinism. Baseline-profile timestamps are not
 * handled yet: the app has no baseline profile module.
 */
@DisableCachingByDefault(because = "It runs two complete builds and must always run them.")
abstract class VerifyReproducibleTask : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:Internal
    abstract val wrapper: RegularFileProperty

    @get:Internal
    abstract val workDirectory: DirectoryProperty

    @get:Internal
    abstract val outputRoot: DirectoryProperty

    /** Build time in seconds. Empty means there is no commit to take it from. */
    @get:Input
    abstract val epoch: Property<String>

    /** Gradle tasks of each build. */
    @get:Input
    abstract val buildTasks: ListProperty<String>

    init {
        buildTasks.convention(listOf(":app:assembleRelease"))
    }

    @Option(option = "build-task", description = "Gradle task to build in both runs (default :app:assembleRelease).")
    fun setBuildTask(task: String) {
        buildTasks.set(listOf(task))
    }

    @TaskAction
    fun verify() {
        val time = epoch.get()
        if (time.isEmpty()) {
            throw GradleException("Cannot fix the build time. Set $SOURCE_DATE_EPOCH, or run in a Git checkout with a commit.")
        }
        val root = outputRoot.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        val runs = listOf("run-1", "run-2").map { name ->
            root.resolve(name).also { runBuild(it, time) }
        }
        val first = apkFiles(runs[0])
        val second = apkFiles(runs[1])
        if (first.isEmpty()) throw GradleException("The build made no APK under ${runs[0]}.")
        val problems = compare(first, second)
        if (problems.isNotEmpty()) {
            throw GradleException("The two builds are not identical:\n" + problems.joinToString("\n") { "  $it" })
        }
        logger.lifecycle("Reproducible: ${first.size} APK file(s) are byte-identical in both builds ($SOURCE_DATE_EPOCH=$time).")
    }

    private fun runBuild(folder: File, time: String) {
        val script = wrapper.get().asFile.absolutePath
        execOperations.exec {
            workingDir(workDirectory.get().asFile)
            environment(SOURCE_DATE_EPOCH, time)
            commandLine(
                listOf(
                    script,
                    "--console=plain",
                    "--no-build-cache",
                    "--no-configuration-cache",
                    "--project-cache-dir",
                    folder.resolve(".gradle").absolutePath,
                    "-P$BUILD_ROOT_PROPERTY=${folder.absolutePath}",
                ) +
                    buildTasks.get(),
            )
        }
    }

    internal companion object {
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_LISTED = 5

        /** All APK files below [root], keyed by the path relative to [root]. */
        fun apkFiles(root: File): Map<String, File> = root.walkTopDown()
            .filter { it.isFile && it.extension == "apk" && it.invariantSeparatorsPath.contains("/outputs/apk/") }
            .associateBy { it.relativeTo(root).invariantSeparatorsPath }

        fun compare(first: Map<String, File>, second: Map<String, File>): List<String> {
            val problems = mutableListOf<String>()
            (first.keys - second.keys).sorted().forEach { problems += "$it exists only in the first build." }
            (second.keys - first.keys).sorted().forEach { problems += "$it exists only in the second build." }
            first.keys.intersect(second.keys).sorted().forEach { key ->
                val a = first.getValue(key)
                val b = second.getValue(key)
                if (sha256(a) != sha256(b)) problems += "$key differs. ${entryDifferences(a, b)}"
            }
            return problems
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /** Names the archive entries that differ in order, content or timestamp (first few only). */
        fun entryDifferences(a: File, b: File): String = runCatching {
            ZipFile(a).use { zipA ->
                ZipFile(b).use { zipB ->
                    val left = zipA.entries().asSequence().map { Triple(it.name, it.crc, it.time) }.toList()
                    val right = zipB.entries().asSequence().map { Triple(it.name, it.crc, it.time) }.toList()
                    val diff = mutableListOf<String>()
                    if (left.map { it.first } != right.map { it.first }) diff += "entry order or names differ"
                    val rightByName = right.associateBy { it.first }
                    left.forEach { (name, crc, time) ->
                        val other = rightByName[name] ?: return@forEach
                        if (other.second != crc) {
                            diff += "$name content differs"
                        } else if (other.third != time) {
                            diff += "$name timestamp differs"
                        }
                    }
                    if (diff.isEmpty()) "Only the archive framing or signature block differs." else diff.take(MAX_LISTED).joinToString(", ")
                }
            }
        }.getOrElse { "Could not read the archives (${it.javaClass.simpleName})." }
    }
}
