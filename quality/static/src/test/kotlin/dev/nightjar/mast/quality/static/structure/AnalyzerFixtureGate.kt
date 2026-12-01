package dev.nightjar.mast.quality.static.structure

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap

/**
 * Every analyzer descriptor `<module>/src/main/assets/analyzers/<detector-with-dashes>.yaml` needs
 * at least one positive and one negative analyzer fixture below the detector's test folder:
 * a folder named `<detector>` (dashes become underscores) anywhere under `<module>/src/test/`.
 *
 * A fixture is the pair `<name>.events.jsonl` and `<name>.expected.yaml` in one folder. Its
 * expected file has a `findings:` list: positive when the list has an entry, negative when it is
 * empty. An expected file without its events file, or one that cannot be read, counts as neither
 * and is a finding of its own.
 *
 * A descriptor in a module that the app includes only in debug builds (`debugImplementation` in
 * [APP_BUILD]) is a test aid, not a detector that ships, and needs no fixtures.
 */
internal object AnalyzerFixtureGate {
    private val DESCRIPTOR = Regex("""^(.+)/src/main/assets/analyzers/([^/]+)\.yaml$""")
    private val DEBUG_DEPENDENCY = Regex("""\bdebugImplementation\s*\(\s*project\s*\(\s*"([:\w-]+)"\s*\)\s*\)""")

    /** The app build file that names the debug-only modules. */
    const val APP_BUILD: String = "app/build.gradle.kts"

    /** The modules (as folder paths, for example `quality`) that the app includes only in debug builds. */
    fun debugOnlyModules(tree: SourceTree): Set<String> {
        val text = tree.read(APP_BUILD) ?: return emptySet()
        return DEBUG_DEPENDENCY.findAll(text)
            .map { it.groupValues[1].removePrefix(":").replace(':', '/') }
            .toSet()
    }
    const val EVENTS: String = ".events.jsonl"
    const val EXPECTED: String = ".expected.yaml"
    const val MAX_EXPECTED_CHARS: Int = 4 * 1024 * 1024

    /** The descriptor stems (file name without `.yaml`) found in [tree], by descriptor path. */
    fun descriptors(tree: SourceTree): Map<String, String> =
        tree.paths.mapNotNull { path -> DESCRIPTOR.matchEntire(path)?.let { path to it.groupValues[2] } }.toMap()

    /**
     * The findings for [tree]. [knownGaps] holds descriptor stems that may lack fixtures for now.
     * A known gap that has both fixtures, or that names no descriptor, is reported in
     * [Result.staleGaps], so the list only shrinks.
     */
    fun check(tree: SourceTree, knownGaps: Set<String> = emptySet()): Result {
        val findings = mutableListOf<StructureFinding>()
        val stems = mutableSetOf<String>()
        val complete = mutableSetOf<String>()
        val debugOnly = debugOnlyModules(tree)
        for ((path, stem) in descriptors(tree)) {
            stems += stem
            val module = path.substringBefore("/src/main/assets/analyzers/")
            if (module in debugOnly) continue
            val detector = stem.replace('-', '_')
            val testRoot = "$module/src/test/"
            val kinds = fixtureKinds(tree, testRoot, detector, findings)
            val missing = buildList {
                if (FixtureKind.POSITIVE !in kinds) add("positive")
                if (FixtureKind.NEGATIVE !in kinds) add("negative")
            }
            if (missing.isEmpty()) {
                complete += stem
                continue
            }
            if (stem in knownGaps) continue
            val example = "$testRoot<package path>/$detector/<name>$EVENTS and <name>$EXPECTED"
            findings += StructureFinding(
                path,
                "no ${missing.joinToString(" and ")} analyzer fixture. Add $example " +
                    "(a positive fixture has findings, a negative one has findings: [])",
            )
        }
        val stale = knownGaps.filter { it !in stems || it in complete }.sorted()
        return Result(findings, stale)
    }

    private fun fixtureKinds(
        tree: SourceTree,
        testRoot: String,
        detector: String,
        findings: MutableList<StructureFinding>,
    ): Set<FixtureKind> {
        val kinds = mutableSetOf<FixtureKind>()
        for (path in tree.paths) {
            if (!path.startsWith(testRoot) || !path.endsWith(EXPECTED)) continue
            val folders = path.removePrefix(testRoot).split('/').dropLast(1)
            if (detector !in folders) continue
            val base = path.removeSuffix(EXPECTED)
            if (!tree.exists(base + EVENTS)) {
                findings += StructureFinding(path, "has no events file. Add ${base + EVENTS}")
                continue
            }
            when (val kind = classify(tree.read(path))) {
                null -> findings += StructureFinding(path, "cannot be read as a findings: list")
                else -> kinds += kind
            }
        }
        return kinds
    }

    /** POSITIVE for a non-empty `findings:` list, NEGATIVE for an empty one, null when unreadable. */
    fun classify(text: String?): FixtureKind? {
        if (text == null || text.length > MAX_EXPECTED_CHARS) return null
        val root = try {
            Yaml.default.parseToYamlNode(text)
        } catch (_: Exception) {
            return null
        }
        if (root !is YamlMap) return null
        val findings = root.entries.entries.firstOrNull { it.key.content == "findings" }?.value
        return when (findings) {
            is YamlList -> if (findings.items.isEmpty()) FixtureKind.NEGATIVE else FixtureKind.POSITIVE
            else -> null
        }
    }

    enum class FixtureKind { POSITIVE, NEGATIVE }

    data class Result(val findings: List<StructureFinding>, val staleGaps: List<String>)
}
