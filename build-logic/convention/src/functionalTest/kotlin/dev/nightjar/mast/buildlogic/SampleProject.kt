package dev.nightjar.mast.buildlogic

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import java.io.File

/**
 * A throwaway Gradle build that applies the convention plugins from the plugin-under-test
 * classpath, with the repository's version catalog and `.editorconfig`, an Android SDK and the
 * shared Gradle cache. Each sample lives in build/functional-samples/<name> of build-logic.
 */
class SampleProject(name: String) {
    val dir: File = runDirectory.resolve(name).apply {
        deleteRecursively()
        mkdirs()
    }

    private val catalog = File(requiredProperty("nightjar.catalog"))
    private val modules = linkedSetOf<String>()

    init {
        val foojay = Regex("""^foojayResolver\s*=\s*"([^"]+)"""", RegexOption.MULTILINE)
            .find(catalog.readText())?.groupValues?.get(1)
            ?: error("The catalog has no foojayResolver version.")
        val sdk = System.getProperty("nightjar.androidSdk")
            ?: error("No Android SDK found: set ANDROID_HOME, or sdk.dir in local.properties.")
        file(
            "settings.gradle.kts",
            """
            pluginManagement {
                repositories {
                    google()
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            plugins {
                id("org.gradle.toolchains.foojay-resolver-convention") version "$foojay"
            }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories {
                    google()
                    mavenCentral()
                }
                versionCatalogs {
                    create("libs") { from(files("${catalog.invariantSeparatorsPath}")) }
                }
            }
            rootProject.name = "sample"
            """,
        )
        file(
            "gradle.properties",
            """
            # No collector flag: the environment may pick one (JAVA_TOOL_OPTIONS), and two
            # collectors stop the JVM at start.
            org.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8
            # The sample runs inside a test of the main build, next to the main build's own
            # daemons. Few workers and no separate Kotlin daemon keep the number of JVMs low, so
            # the memory of the build machine is not used up (a worker or the daemon was killed
            # with "The paging file is too small" when this was not set).
            org.gradle.parallel=false
            org.gradle.workers.max=2
            kotlin.compiler.execution.strategy=in-process
            org.gradle.configuration-cache=true
            org.gradle.configuration-cache.problems=fail
            org.gradle.caching=false
            android.useAndroidX=true
            android.nonTransitiveRClass=true
            kotlin.code.style=official
            """,
        )
        // Properties files need ':' escaped; Android Lint checks it in the app module.
        file("local.properties", "sdk.dir=${File(sdk).invariantSeparatorsPath.replace(":", "\\:")}\n")
        file("build.gradle.kts", "plugins {\n    id(\"nightjar.root\")\n}\n")
        val editorConfig = catalog.parentFile.parentFile.resolve(".editorconfig")
        if (editorConfig.isFile) editorConfig.copyTo(dir.resolve(".editorconfig"), overwrite = true)
    }

    /** Adds a module that applies [plugin] and nothing else, plus optional extra build script lines. */
    fun module(path: String, plugin: String, extra: String = ""): SampleProject {
        modules += path
        val folder = path.removePrefix(":").replace(':', '/')
        val script = buildString {
            append("plugins {\n    id(\"").append(plugin).append("\")\n}\n")
            if (extra.isNotBlank()) append('\n').append(extra.trimIndent()).append('\n')
        }
        file("$folder/build.gradle.kts", script)
        return this
    }

    /** Writes a file relative to the sample root; the text is trimmed of common indentation. */
    fun file(relativePath: String, text: String): SampleProject {
        val target = dir.resolve(relativePath)
        target.parentFile.mkdirs()
        val content = text.trimIndent()
        target.writeText(if (content.endsWith("\n")) content else content + "\n")
        return this
    }

    fun build(vararg arguments: String, environment: Map<String, String> = emptyMap()): BuildResult =
        runner(arguments.toList(), environment).build()

    fun buildAndFail(vararg arguments: String, environment: Map<String, String> = emptyMap()): BuildResult =
        runner(arguments.toList(), environment).buildAndFail()

    private fun runner(arguments: List<String>, environment: Map<String, String>): GradleRunner {
        writeIncludes()
        val runner = GradleRunner.create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withTestKitDir(File(requiredProperty("nightjar.gradleUserHome")))
            .withArguments(arguments + listOf("--stacktrace", "--warning-mode=all"))
            .forwardOutput()
        if (environment.isNotEmpty()) runner.withEnvironment(System.getenv() + environment)
        return runner
    }

    private fun writeIncludes() {
        val settings = dir.resolve("settings.gradle.kts")
        val base = settings.readText().substringBefore(INCLUDES_MARKER).trimEnd()
        val includes = modules.joinToString("\n") { "include(\"$it\")" }
        settings.writeText("$base\n$INCLUDES_MARKER\n$includes\n")
    }

    companion object {
        private const val INCLUDES_MARKER = "// sample modules"

        /**
         * Samples of this test process live in their own folder, named after its process id, so
         * two builds running the functional tests at once never delete each other's samples.
         * Folders of processes that have ended are removed.
         */
        private val runDirectory: File by lazy {
            val root = File(requiredProperty("nightjar.workDir"))
            root.listFiles()?.forEach { old ->
                val pid = old.name.removePrefix("run-").toLongOrNull()
                val ended = pid == null || !ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
                if (ended) old.deleteRecursively()
            }
            root.resolve("run-${ProcessHandle.current().pid()}").apply { mkdirs() }
        }

        private fun requiredProperty(name: String): String =
            System.getProperty(name) ?: error("System property $name is not set; run through Gradle.")
    }
}

/** The class file major version of a compiled class (61 is Java 17). */
fun classMajorVersion(classFile: File): Int {
    val bytes = classFile.readBytes()
    require(bytes.size > 8 && bytes[0] == 0xCA.toByte() && bytes[1] == 0xFE.toByte()) { "$classFile is not a class file." }
    return ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
}
