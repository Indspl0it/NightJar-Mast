package dev.nightjar.mast.quality.static.transparency

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import java.io.File

/** One transparency problem of one descriptor file. */
internal data class TransparencyProblem(val path: String, val problem: String) {
    override fun toString(): String = "$path: $problem"
}

/**
 * The analyzer transparency check.
 *
 * - Sources and changelog: every descriptor has at least one source and a changelog entry whose
 *   version is the descriptor version.
 * - False-positive note: every descriptor lists at least one harmless cause
 *   (`strings.innocentCauses`), and every key resolves to a string resource of the detection
 *   module.
 * - Version bump: when the detection logic of a descriptor changed against the merge base, the
 *   version is higher than before and the changelog has a new entry for it. The detection logic
 *   is the transitions and states, the signature predicate and emit, the signals and the
 *   descriptor-wide signal class and incident type, the gates, the rate settings, and the
 *   Kotlin implementation folder of a Kotlin analyzer.
 */
internal object TransparencyCheck {

    /** The descriptor folder, relative to the repository root. */
    const val DESCRIPTOR_DIR: String = "core/detection/src/main/assets/analyzers"

    /** The resource folder of the detection module, relative to the repository root. */
    const val RES_DIR: String = "core/detection/src/main/res"

    /** The source folder of the Kotlin analyzers, relative to the repository root. */
    const val KOTLIN_DIR: String = "core/detection/src/main/kotlin"

    private val RESOURCE_NAME = Regex("""<(?:string|plurals)\s+name\s*=\s*"([^"]+)"""")

    /** Returns the sources, changelog and false-positive note problems of [descriptor]. */
    fun descriptorProblems(
        path: String,
        descriptor: AnalyzerDescriptor,
        stringKeys: Set<String>,
    ): List<TransparencyProblem> {
        val problems = mutableListOf<TransparencyProblem>()
        if (descriptor.sources.isEmpty() || descriptor.sources.any { it.ref.isBlank() }) {
            problems += TransparencyProblem(path, "sources must list at least one source, and no source may be blank")
        }
        if (descriptor.changelog.none { it.version == descriptor.version }) {
            problems += TransparencyProblem(path, "the changelog has no entry for version ${descriptor.version}")
        }
        val innocent = descriptor.strings.innocentCauses
        if (innocent.isEmpty()) {
            problems += TransparencyProblem(path, "strings.innocentCauses must name at least one false-positive note")
        }
        for (ref in innocent) {
            if (ref.key !in stringKeys) {
                problems += TransparencyProblem(path, "the false-positive note ${ref.value} does not resolve")
            }
        }
        return problems
    }

    /**
     * Returns the version-bump problems of a descriptor whose merge-base form is [old] and whose
     * current form is [new]. [implementationChanged] is true when the Kotlin implementation folder
     * changed. A new descriptor ([old] null) needs no bump.
     */
    fun bumpProblems(
        path: String,
        old: AnalyzerDescriptor?,
        new: AnalyzerDescriptor,
        implementationChanged: Boolean,
    ): List<TransparencyProblem> {
        if (old == null) return emptyList()
        val changed = logicChanges(old, new) +
            if (implementationChanged) listOf("Kotlin implementation") else emptyList()
        return versionProblems(path, changed, old.version, old.changelog.map { it.version }.toSet(), new)
    }

    /**
     * Returns the version-bump problems when the parts [changed] differ: the new version must be
     * above [oldVersion], and the changelog needs an entry for it that [oldChangelog] did not have.
     */
    fun versionProblems(
        path: String,
        changed: List<String>,
        oldVersion: Int,
        oldChangelog: Set<Int>,
        new: AnalyzerDescriptor,
    ): List<TransparencyProblem> {
        if (changed.isEmpty()) return emptyList()
        val what = changed.joinToString(", ")
        val problems = mutableListOf<TransparencyProblem>()
        if (new.version <= oldVersion) {
            problems += TransparencyProblem(
                path,
                "$what changed, but the version stays ${new.version}: raise it above $oldVersion",
            )
        }
        if (new.changelog.none { it.version == new.version && it.version !in oldChangelog }) {
            problems += TransparencyProblem(
                path,
                "$what changed, but the changelog has no new entry for version ${new.version}",
            )
        }
        return problems
    }

    /**
     * Compares the current descriptor [new] (text [newText]) with its merge-base text [oldText].
     * A new file ([oldText] null) needs no bump. When the old text no longer decodes (for example
     * after a schema change), every text change counts as a logic change, and the old version and
     * changelog versions are read from the text. When even the old version cannot be read, that
     * is a problem: an unknown old version never passes.
     */
    fun compare(
        path: String,
        oldText: String?,
        newText: String,
        new: AnalyzerDescriptor,
        implementationChanged: Boolean,
    ): List<TransparencyProblem> {
        if (oldText == null) return emptyList()
        val old = runCatching { AnalyzerDescriptorYaml.decode(oldText) }.getOrNull()
        if (old != null) return bumpProblems(path, old, new, implementationChanged)
        val changed = buildList {
            if (oldText != newText) add("the descriptor (its merge-base form does not decode)")
            if (implementationChanged) add("Kotlin implementation")
        }
        if (changed.isEmpty()) return emptyList()
        val oldVersion = OLD_VERSION.find(oldText)?.groupValues?.get(1)?.toIntOrNull()
            ?: return listOf(TransparencyProblem(path, "the merge-base version cannot be read, so the bump is unknown"))
        val oldChangelog = OLD_CHANGELOG_VERSION.findAll(oldText).mapNotNull { it.groupValues[1].toIntOrNull() }.toSet()
        return versionProblems(path, changed, oldVersion, oldChangelog, new)
    }

    private val OLD_VERSION = Regex("""(?m)^version:[ \t]*(\d{1,9})[ \t]*$""")
    // A block entry ("- version: 1") or a flow entry ("- { version: 1, ... }").
    private val OLD_CHANGELOG_VERSION = Regex("""(?m)^[ \t]*-[ \t]*\{?[ \t]*version:[ \t]*(\d{1,9})\b""")

    /** The names of the detection-logic parts that differ between [old] and [new]. */
    fun logicChanges(old: AnalyzerDescriptor, new: AnalyzerDescriptor): List<String> {
        val parts = listOf<Pair<String, (AnalyzerDescriptor) -> Any?>>(
            "transitions" to { it.transitions },
            "states" to { it.states },
            "predicate" to { it.predicate },
            "emit" to { it.emit },
            "signals" to { it.signals },
            "signal_class" to { it.signalClass },
            "incident_type" to { it.incidentType },
            "gates" to { it.gates },
            "rate settings" to { listOf(it.metric, it.baseline, it.test, it.threshold) },
            "implementation" to { it.implementation },
        )
        return parts.filter { (_, part) -> part(old) != part(new) }.map { it.first }
    }

    /**
     * The implementation folder of a Kotlin analyzer, relative to the repository root, or null
     * for a declarative analyzer. The folder is the package of the implementation class: the name
     * parts before the first part that starts with a capital letter (so a nested class works).
     */
    fun implementationFolder(descriptor: AnalyzerDescriptor): String? {
        val className = descriptor.kotlinClassName ?: return null
        val packageParts = className.split('.').takeWhile { part -> part.firstOrNull()?.isLowerCase() == true }
        return if (packageParts.isEmpty()) null else "$KOTLIN_DIR/${packageParts.joinToString("/")}"
    }

    /** Reads the string and plurals resource names of the detection module. */
    fun stringKeys(root: File): Set<String> {
        val res = File(root, RES_DIR)
        require(res.isDirectory) { "The folder $RES_DIR is missing under $root." }
        return res.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith("values") }
            .flatMap { dir -> dir.listFiles().orEmpty().filter { it.isFile && it.extension == "xml" } }
            .flatMap { file -> RESOURCE_NAME.findAll(file.readText()).map { it.groupValues[1] }.toList() }
            .toSet()
    }

    /** Reads every descriptor file: its path relative to the root, and its text. */
    fun descriptorFiles(root: File): List<Pair<String, String>> {
        val dir = File(root, DESCRIPTOR_DIR)
        require(dir.isDirectory) { "The folder $DESCRIPTOR_DIR is missing under $root." }
        return dir.listFiles().orEmpty()
            .filter { it.isFile && it.extension == "yaml" }
            .sortedBy { it.name }
            .map { "$DESCRIPTOR_DIR/${it.name}" to it.readText() }
    }

    /** Decodes [text], or returns the decode problem as a transparency problem. */
    fun decode(path: String, text: String): Pair<AnalyzerDescriptor?, TransparencyProblem?> = try {
        AnalyzerDescriptorYaml.decode(text) to null
    } catch (e: RuntimeException) {
        null to TransparencyProblem(path, "the descriptor does not decode: ${e.message}")
    }

    /** Finds the repository root: the first folder at or above the working folder with settings.gradle.kts. */
    fun repositoryRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, DESCRIPTOR_DIR).isDirectory) return dir
            dir = dir.parentFile
        }
        error("No repository root above ${System.getProperty("user.dir")}.")
    }
}
