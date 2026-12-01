package dev.nightjar.mast.quality.static.principles

import dev.nightjar.mast.quality.static.structure.SourceTree
import dev.nightjar.mast.quality.static.structure.StructureFinding

/**
 * Microkernel principle: plug-ins (analyzers, actions, triggers, backends, OEM extensions and UI
 * contributions, all of them `Plugin` types) join through Hilt multibindings, never through a
 * central list.
 *
 * - [bindingFindings]: a `@Binds` or `@Provides` function in a Hilt module that returns one of the
 *   plug-in contribution types ([CONTRIBUTION_TYPES]: detectors, actions, triggers and the
 *   providers and OEM extensions that claim capabilities) must also carry `@IntoSet`, `@IntoMap`
 *   or `@ElementsIntoSet`. A binding of a concrete class, or of a plug-in interface that has one
 *   implementation (for example `SimProvider` or `NvStore`), is a single binding, not a
 *   contribution, and is fine.
 * - [classLiteralFindings]: no production Kotlin file outside `:app` names more than one concrete
 *   plug-in class by class literal (`Foo::class`), because such a file is a central registry.
 */
internal object MicrokernelScan {
    private val FUNCTION = Regex(
        """((?:@[\w.]+(?:\([^)]*\))?\s+)+)(?:(?:public|internal|private|protected|abstract|override|open)\s+)*""" +
            """fun\s+(?:<[^>]*>\s*)?(\w+)\s*\(""",
    )
    private val ANNOTATION = Regex("""@([\w.]+)""")
    private val CONTRIBUTING = setOf("Binds", "Provides")
    private val MULTIBINDING = setOf("IntoSet", "IntoMap", "ElementsIntoSet")
    private val CLASS_LITERAL = Regex("""\b([A-Z][A-Za-z0-9_]*)::class\b""")
    private const val SHOWN = 2

    /** The plug-in types that join through a multibinding: one binding each adds one contribution. */
    val CONTRIBUTION_TYPES: Set<String> = setOf(
        "Analyzer",
        "ActionPlugin",
        "Trigger",
        "ObservationProvider",
        "OemExtension",
    )

    fun bindingFindings(tree: SourceTree, pluginTypes: Set<String>): List<StructureFinding> {
        val findings = mutableListOf<StructureFinding>()
        for (path in tree.paths) {
            if (!path.endsWith(".kt") || !KotlinTypes.isMainSource(path)) continue
            val code = KotlinTypes.code(tree, path) ?: continue
            if (!code.contains("@Module")) continue
            for (match in FUNCTION.findAll(code)) {
                val annotations = ANNOTATION.findAll(match.groupValues[1])
                    .map { it.groupValues[1].substringAfterLast('.') }
                    .toSet()
                if (annotations.none { it in CONTRIBUTING }) continue
                val returnType = returnTypeAfter(code, match.range.last + 1) ?: continue
                if (returnType !in pluginTypes || returnType !in CONTRIBUTION_TYPES) continue
                if (annotations.none { it in MULTIBINDING }) {
                    findings += StructureFinding(
                        "$path:${KotlinTypes.lineOf(code, match.range.first)}",
                        "${match.groupValues[2]} binds the plug-in type $returnType without @IntoSet or @IntoMap",
                    )
                }
            }
        }
        return findings
    }

    /** The simple name of the return type after the parameter list that opens before [start]. */
    fun returnTypeAfter(code: String, start: Int): String? {
        var depth = 1
        var i = start
        while (i < code.length && depth > 0) {
            when (code[i]) {
                '(' -> depth++
                ')' -> depth--
            }
            i++
        }
        if (depth != 0) return null
        val match = Regex("""^\s*:\s*([\w.]+)""").find(code.substring(i, minOf(code.length, i + 300))) ?: return null
        return match.groupValues[1].substringAfterLast('.')
    }

    fun classLiteralFindings(tree: SourceTree, implementations: Set<String>): List<StructureFinding> {
        val findings = mutableListOf<StructureFinding>()
        for (path in tree.paths) {
            if (!path.endsWith(".kt") || !KotlinTypes.isMainSource(path)) continue
            if (path.startsWith("app/") || path.startsWith("build-logic/")) continue
            val code = KotlinTypes.code(tree, path) ?: continue
            if (!code.contains("::class")) continue
            val named = CLASS_LITERAL.findAll(code)
                .map { it.groupValues[1] }
                .filter { it in implementations }
                .toSortedSet()
            if (named.size > 1) {
                val shown = named.take(SHOWN).joinToString(", ")
                val more = if (named.size > SHOWN) " and ${named.size - SHOWN} more" else ""
                findings += StructureFinding(
                    path,
                    "lists ${named.size} plug-in classes by class literal ($shown$more). " +
                        "Contribute each one with @IntoSet or @IntoMap instead",
                )
            }
        }
        return findings
    }
}
