package dev.nightjar.mast.quality.static.principles

import dev.nightjar.mast.quality.static.structure.SourceTree
import dev.nightjar.mast.quality.static.structure.StructureFinding

/**
 * The domain enums `Level` and `Verdict` have one definition, in the frozen
 * API module. A class, object, interface or type alias with one of these names in any other
 * production Kotlin file is a second definition.
 *
 * [KNOWN_DOMAIN_DUPLICATES] lists the second definitions that existed when this scan was added.
 * They are skipped until their owners remove them. An entry that no longer matches a definition is
 * reported, so the list only shrinks.
 */
internal object DomainEnumScan {
    val NAMES: Set<String> = setOf("Level", "Verdict")
    const val OWNER_PREFIX: String = "core/api/src/main/kotlin/dev/nightjar/mast/core/api/"
    private val DECLARATION = Regex("""\b(class|object|interface|typealias)\s+(Level|Verdict)\b""")

    /** One definition: the file path and the type name. */
    data class Definition(val path: String, val name: String, val line: Int)

    fun definitions(tree: SourceTree): List<Definition> {
        val out = mutableListOf<Definition>()
        for (path in tree.paths) {
            if (!path.endsWith(".kt") || !KotlinTypes.isMainSource(path) || path.startsWith("build-logic/")) continue
            val code = KotlinTypes.code(tree, path) ?: continue
            if (NAMES.none { code.contains(it) }) continue
            for (match in DECLARATION.findAll(code)) {
                out += Definition(path, match.groupValues[2], KotlinTypes.lineOf(code, match.range.first))
            }
        }
        return out
    }

    data class Result(val findings: List<StructureFinding>, val staleExceptions: List<String>)

    /**
     * Types in the API module that share a domain name but are another concept. Each entry is a
     * file path and a type name, and covers only that file.
     */
    val OTHER_CONCEPTS: Set<Pair<String, String>> = setOf(
        // NjLog.Level is the log priority (VERBOSE to ASSERT), not the protection level.
        "${OWNER_PREFIX}security/NjLog.kt" to "Level",
    )

    fun check(tree: SourceTree, known: Set<Pair<String, String>> = emptySet()): Result {
        val definitions = definitions(tree).filter { (it.path to it.name) !in OTHER_CONCEPTS }
        val findings = mutableListOf<StructureFinding>()
        for (name in NAMES.sorted()) {
            val owned = definitions.filter { it.name == name && it.path.startsWith(OWNER_PREFIX) }
            when {
                owned.isEmpty() -> findings += StructureFinding(OWNER_PREFIX, "has no definition of $name")
                owned.size > 1 -> owned.drop(1).forEach {
                    findings += StructureFinding(
                        "${it.path}:${it.line}",
                        "defines $name a second time in the API module",
                    )
                }
            }
        }
        for (definition in definitions) {
            if (definition.path.startsWith(OWNER_PREFIX)) continue
            if ((definition.path to definition.name) in known) continue
            findings += StructureFinding(
                "${definition.path}:${definition.line}",
                "defines ${definition.name} again. Use the one in the core API module",
            )
        }
        val present = definitions.map { it.path to it.name }.toSet()
        val stale = known.filter { it !in present }.map { "${it.first} ${it.second}" }.sorted()
        return Result(findings, stale)
    }
}

/**
 * Second definitions that existed when the domain enum scan was added. Each entry is a file path
 * and a type name. Never add an entry: remove one when its owner moves to the API type.
 */
internal val KNOWN_DOMAIN_DUPLICATES: Set<Pair<String, String>> = setOf(
    // Integer codes of the verdict column in the store rows.
    "core/store/src/main/kotlin/dev/nightjar/mast/store/api/IncidentRows.kt" to "Verdict",
)
