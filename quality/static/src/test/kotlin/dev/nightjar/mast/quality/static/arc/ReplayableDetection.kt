package dev.nightjar.mast.quality.static.arc

import dev.nightjar.mast.quality.static.hardban.SourceText
import dev.nightjar.mast.quality.static.structure.SourceTree
import dev.nightjar.mast.quality.static.structure.StructureFinding

/**
 * Detection is replayable offline: the replay command line runs on a plain JVM, so the analyzer
 * code must not need Android.
 *
 * - [androidFindings]: production code of `:core:detection` names no `android.*` or `androidx.*`
 *   type (`androidx.annotation` excepted). An analyzer class (`*Analyzer.kt`) never does. Other
 *   files may only when they are on the adapter list: an Android adapter that the replay replaces
 *   with a JVM one or never loads. A stale adapter entry is reported. Hilt modules are not
 *   scanned: the replay builds the pipeline without Hilt and never loads them.
 * - [implementationFindings]: an analyzer descriptor with `implementation: kotlin:<class>` names a
 *   class in the package `dev.nightjar.mast.detection.analyzers.<detector>`, inside `:core:detection`,
 *   so the replay finds it on its class path. Descriptors in the rule language need no class.
 * - [replayModuleFindings]: `:replay` runs on a plain JVM: a JVM module, or an Android library
 *   whose command line is compiled into the local unit tests (the JVM test class path). Never an
 *   Android application.
 */
internal object ReplayableDetection {
    const val DETECTION_MAIN: String = "core/detection/src/main/"
    const val ANALYZER_PACKAGE: String = "dev.nightjar.mast.detection.analyzers."
    const val REPLAY_BUILD: String = "replay/build.gradle.kts"
    // The analyzer folders, then the rule language (last).
    private val NEVER_ANDROID = listOf(
        "core/detection/src/main/kotlin/dev/nightjar/mast/detection/analyzers/",
        "core/detection/src/main/kotlin/dev/nightjar/mast/detection/dsl/",
    )
    private val HILT_MODULE = Regex("""(?m)^\s*@(dagger\.)?Module\b""")
    private val HILT_INSTALL = Regex("""@(dagger\.hilt\.)?InstallIn\s*\(""")

    // Not after a dot or a letter, so "com.android.phone" in a string is not a reference.
    private val ANDROID_REF = Regex("""(?<![\w.])(android|androidx)\.[a-z]\w*(\.\w+)*""")
    private val DESCRIPTOR = Regex("""^core/detection/src/main/assets/analyzers/([^/]+)\.yaml$""")
    private val IMPLEMENTATION = Regex("""(?m)^implementation:\s*["']?([^"'#\s]+)""")
    private val JVM_PLUGIN =
        Regex("""libs\.plugins\.nightjar\.jvm\.(application|library)|id\("org\.jetbrains\.kotlin\.jvm"\)""")
    private val ANDROID_PLUGIN = Regex("""libs\.plugins\.nightjar\.android\.|com\.android\.(application|library)""")
    private val ANDROID_LIBRARY = Regex("""libs\.plugins\.nightjar\.android\.library\b|com\.android\.library""")
    private val CLI_IN_LOCAL_TESTS =
        Regex("""getByName\(\s*"test"\s*\)\s*\{[^}]*kotlin\.directories\.add\(\s*"src/cli/kotlin"\s*\)""")

    data class Result(val findings: List<StructureFinding>, val staleAdapters: List<String>)

    /** The Android references in [code], `androidx.annotation` excepted, with their line. */
    fun androidRefs(code: String): List<Pair<Int, String>> =
        ANDROID_REF.findAll(code)
            .filterNot { it.value.startsWith("androidx.annotation.") || it.value == "androidx.annotation" }
            .map { lineOf(code, it.range.first) to it.value }
            .toList()

    fun androidFindings(tree: SourceTree, adapters: Set<String>): Result {
        val findings = mutableListOf<StructureFinding>()
        val withAndroid = mutableSetOf<String>()
        for (path in tree.paths) {
            if (!path.startsWith(DETECTION_MAIN) || !(path.endsWith(".kt") || path.endsWith(".java"))) continue
            val code = tree.read(path)?.let { SourceText.stripComments(it) } ?: continue
            val refs = androidRefs(code)
            if (refs.isEmpty()) continue
            withAndroid += path
            // The replay builds the pipeline without Hilt, so it never loads a Hilt module.
            if (HILT_MODULE.containsMatchIn(code) && HILT_INSTALL.containsMatchIn(code)) continue
            val inAnalyzerFolder = NEVER_ANDROID.any { path.startsWith(it) }
            // An analyzer class or a rule-language file can never be an adapter.
            val never = inAnalyzerFolder && (path.endsWith("Analyzer.kt") || path.startsWith(NEVER_ANDROID.last()))
            if (path in adapters && !never) continue
            val (line, ref) = refs.first()
            val why = if (inAnalyzerFolder) "Analyzers and the rule language must run on a plain JVM" else
                "Move it to an Android adapter that the replay replaces"
            val more = if (refs.size > 1) " and ${refs.size - 1} more" else ""
            findings += StructureFinding("$path:$line", "names $ref$more. $why")
        }
        val stale = adapters.filter { it !in withAndroid }.sorted()
        return Result(findings, stale)
    }

    fun implementationFindings(tree: SourceTree): List<StructureFinding> {
        val findings = mutableListOf<StructureFinding>()
        for (path in tree.paths) {
            val stem = DESCRIPTOR.matchEntire(path)?.groupValues?.get(1) ?: continue
            val text = tree.read(path) ?: continue
            val value = IMPLEMENTATION.find(text)?.groupValues?.get(1) ?: continue
            val detector = stem.replace('-', '_')
            val expected = ANALYZER_PACKAGE + detector
            if (!value.startsWith("kotlin:")) {
                findings += StructureFinding(path, "implementation \"$value\" is not kotlin:<class>")
                continue
            }
            val className = value.removePrefix("kotlin:")
            val packageName = className.substringBeforeLast('.', missingDelimiterValue = "")
            if (packageName != expected) {
                findings += StructureFinding(
                    path,
                    "implementation $className is outside the package $expected, so the replay cannot find it",
                )
            }
        }
        return findings
    }

    fun replayModuleFindings(tree: SourceTree): List<StructureFinding> {
        val text = tree.read(REPLAY_BUILD) ?: return listOf(StructureFinding(REPLAY_BUILD, "is missing"))
        val code = SourceText.stripComments(text)
        return when {
            JVM_PLUGIN.containsMatchIn(code) -> emptyList()
            // An Android library whose command line is compiled into the local unit tests runs
            // on the JVM test class path, without a device.
            ANDROID_LIBRARY.containsMatchIn(code) && CLI_IN_LOCAL_TESTS.containsMatchIn(code) -> emptyList()
            ANDROID_PLUGIN.containsMatchIn(code) -> listOf(
                StructureFinding(
                    REPLAY_BUILD,
                    "applies an Android plug-in and does not run its command line on the JVM test class path " +
                        "(kotlin.directories.add(\"src/cli/kotlin\") in the test source set). The replay must run on a plain JVM",
                ),
            )
            else -> listOf(StructureFinding(REPLAY_BUILD, "applies no JVM plug-in (nightjar.jvm.application)"))
        }
    }

    private fun lineOf(text: String, index: Int): Int {
        var line = 1
        for (i in 0 until minOf(index, text.length)) if (text[i] == '\n') line++
        return line
    }
}

/**
 * Runtime files of `:core:detection` that hold an Android adapter. The replay uses the JVM
 * alternative named in each comment. Never add an analyzer or rule-language file here.
 */
internal val DETECTION_ANDROID_ADAPTERS: Set<String> = setOf(
    // AssetManagerAnalyzerSource. The replay uses ClassPathAnalyzerSource from the same file.
    "core/detection/src/main/kotlin/dev/nightjar/mast/detection/runtime/compile/AnalyzerAssets.kt",
    // ThreadCpuClock.ANDROID. The replay passes a JVM thread clock.
    "core/detection/src/main/kotlin/dev/nightjar/mast/detection/runtime/exec/SchedulerConfig.kt",
)
