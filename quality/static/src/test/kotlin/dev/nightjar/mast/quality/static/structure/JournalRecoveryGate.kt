package dev.nightjar.mast.quality.static.structure

import dev.nightjar.mast.quality.static.hardban.SourceText

/**
 * The journal core recovers the transactions that began but did not commit. Each class in [CORE]
 * must exist in the production code of its module and have a test class `<Class>Test` in the
 * test sources of the same module. The test file must declare that class.
 *
 * Actions are not checked one by one: the owner stopped the per-action safety work, and every
 * action recovers through the journal core. [actionClasses] and [supertypeList] stay for the
 * other scans that read action classes.
 */
internal object JournalRecoveryGate {
    private val MAIN_KOTLIN = Regex("""^(.+)/src/main/(kotlin|java)/.+\.kt$""")
    private val DECLARATION = Regex("""\b(class|object)\s+([A-Z][A-Za-z0-9_]*)""")
    private val MODIFIERS_BEFORE = Regex("""\b(abstract|sealed|interface|annotation|enum)\s+(\w+\s+)*$""")
    private val SUPERTYPE = Regex("""(^|[\s,:])(dev\.nightjar\.mast\.core\.api\.action\.)?ActionPlugin\s*(\(|,|\{|$)""")
    private const val MAX_HEADER_CHARS = 4_000
    private val EXCLUDED_MODULES = setOf("core/api")

    /** One production action: its class name and the file that declares it. */
    data class ActionClass(val name: String, val path: String, val module: String)

    /** The concrete ActionPlugin classes in [tree]. */
    fun actionClasses(tree: SourceTree): List<ActionClass> {
        val out = mutableListOf<ActionClass>()
        for (path in tree.paths) {
            val match = MAIN_KOTLIN.matchEntire(path) ?: continue
            val module = match.groupValues[1]
            if (module in EXCLUDED_MODULES) continue
            val text = tree.read(path) ?: continue
            if (!text.contains("ActionPlugin")) continue
            val code = SourceText.stripComments(text)
            for (declaration in DECLARATION.findAll(code)) {
                val lineStart = code.lastIndexOf('\n', declaration.range.first) + 1
                val before = code.substring(lineStart, declaration.range.first)
                if (MODIFIERS_BEFORE.containsMatchIn(before)) continue
                val supertypes = supertypeList(code, declaration.range.last + 1) ?: continue
                if (SUPERTYPE.containsMatchIn(supertypes)) {
                    out += ActionClass(declaration.groupValues[2], path, module)
                }
            }
        }
        return out
    }

    /**
     * The text of the supertype list that follows a class name at [start]: after the optional
     * type parameters and primary constructor, from the `:` to the body `{` or the end of the
     * declaration. Null when the class has no supertype list.
     */
    fun supertypeList(code: String, start: Int): String? {
        var i = start
        val end = minOf(code.length, start + MAX_HEADER_CHARS)
        var depth = 0
        while (i < end) {
            val ch = code[i]
            when {
                ch == '(' || ch == '<' -> depth++
                // The arrow of a function type ("(Int) -> Unit") is not a closing bracket.
                ch == '>' && i > 0 && code[i - 1] == '-' -> Unit
                (ch == ')' || ch == '>') && depth > 0 -> depth--
                depth == 0 && ch == ':' -> return code.substring(i + 1, supertypeEnd(code, i + 1, end))
                depth == 0 && (ch == '{' || ch == '=') -> return null
                depth == 0 && ch == '\n' && nextLineStartsDeclaration(code, i + 1) -> return null
            }
            i++
        }
        return null
    }

    /** The end of a supertype list: the body `{`, a blank line or a line that starts a new declaration. */
    private fun supertypeEnd(code: String, from: Int, limit: Int): Int {
        var i = from
        while (i < limit) {
            val ch = code[i]
            if (ch == '{') return i
            if (ch == '\n') {
                if (code.getOrNull(i + 1) == '\n' || nextLineStartsDeclaration(code, i + 1)) return i
            }
            i++
        }
        return limit
    }

    private fun nextLineStartsDeclaration(code: String, from: Int): Boolean {
        val rest = code.substring(from, minOf(code.length, from + 80)).trimStart()
        return DECLARATION_STARTS.any { rest.startsWith(it) }
    }

    private val DECLARATION_STARTS = listOf(
        "class ", "object ", "interface ", "fun ", "val ", "var ", "@", "internal ", "private ", "public ",
        "protected ", "abstract ", "sealed ", "data ", "enum ", "open ", "override ", "typealias ",
    )

    /** One journal core class: the module, the class name and what it does. */
    data class CoreClass(val module: String, val name: String, val role: String)

    /** The journal core classes that must have a recovery test. */
    val CORE: List<CoreClass> = listOf(
        CoreClass(
            "core/enforcement",
            "JournalStartupResolver",
            "commits, aborts or reverts each open journal record at start, from the value on the device",
        ),
    )

    fun check(tree: SourceTree, core: List<CoreClass> = CORE): List<StructureFinding> {
        val findings = mutableListOf<StructureFinding>()
        for (entry in core) {
            val mainPath = tree.paths.firstOrNull { path ->
                path.startsWith("${entry.module}/src/main/") && path.endsWith("/${entry.name}.kt") &&
                    declares(tree, path, entry.name)
            }
            if (mainPath == null) {
                findings += StructureFinding(
                    entry.module,
                    "has no journal core class ${entry.name}. Update JournalRecoveryGate.CORE",
                )
                continue
            }
            val testName = entry.name + "Test"
            val testPrefix = "${entry.module}/src/test/"
            val found = tree.paths.any { path ->
                path.startsWith(testPrefix) && path.endsWith("/$testName.kt") && declares(tree, path, testName)
            }
            if (!found) {
                val packagePath = mainPath.substringAfter("/src/main/").substringAfter('/').substringBeforeLast('/')
                findings += StructureFinding(
                    mainPath,
                    "journal core class ${entry.name} has no recovery test. " +
                        "Add ${testPrefix}kotlin/$packagePath/$testName.kt " +
                        "(a begun but not committed transaction recovers)",
                )
            }
        }
        return findings
    }

    private fun declares(tree: SourceTree, path: String, name: String): Boolean {
        val text = tree.read(path) ?: return false
        return Regex("""\bclass\s+${Regex.escape(name)}\b""").containsMatchIn(SourceText.stripComments(text))
    }
}
