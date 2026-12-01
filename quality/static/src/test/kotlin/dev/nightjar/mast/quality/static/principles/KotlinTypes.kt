package dev.nightjar.mast.quality.static.principles

import dev.nightjar.mast.quality.static.hardban.SourceText
import dev.nightjar.mast.quality.static.structure.JournalRecoveryGate
import dev.nightjar.mast.quality.static.structure.SourceTree

/** One Kotlin type declaration found by a text scan. Names are simple names. */
internal data class TypeDecl(
    val name: String,
    val isInterface: Boolean,
    val isAbstract: Boolean,
    val supertypes: Set<String>,
    val path: String,
    val line: Int,
)

/**
 * A light text scan of Kotlin declarations. It reads class, object and interface headers and
 * their supertype lists. It does not resolve imports: names are compared by simple name.
 */
internal object KotlinTypes {
    private val DECLARATION = Regex("""\b(class|object|interface)\s+([A-Z][A-Za-z0-9_]*)""")
    private val ABSTRACT_BEFORE = Regex("""\b(abstract|sealed)\s+(\w+\s+)*$""")
    private val SKIP_BEFORE = Regex("""\b(annotation|enum)\s+(\w+\s+)*$""")

    /** True for a production Kotlin or Java source path. */
    fun isMainSource(path: String): Boolean =
        "/src/main/" in path && (path.endsWith(".kt") || path.endsWith(".java"))

    /** Comment-free code of [path], or null when it cannot be read. */
    fun code(tree: SourceTree, path: String): String? = tree.read(path)?.let { SourceText.stripComments(it) }

    /** The declarations in the files of [tree] that pass [filter]. */
    fun declarations(tree: SourceTree, filter: (String) -> Boolean): List<TypeDecl> {
        val out = mutableListOf<TypeDecl>()
        for (path in tree.paths) {
            if (!path.endsWith(".kt") || !filter(path)) continue
            val code = code(tree, path) ?: continue
            out += declarationsIn(path, code)
        }
        return out
    }

    fun declarationsIn(path: String, code: String): List<TypeDecl> {
        val out = mutableListOf<TypeDecl>()
        for (match in DECLARATION.findAll(code)) {
            val lineStart = code.lastIndexOf('\n', match.range.first) + 1
            val before = code.substring(lineStart, match.range.first)
            if (SKIP_BEFORE.containsMatchIn(before)) continue
            // "fun interface X" is an interface; "Foo::class" never matches (no space before the name).
            val isInterface = match.groupValues[1] == "interface"
            val supertypes = JournalRecoveryGate.supertypeList(code, match.range.last + 1)
                ?.let { supertypeNames(it) }
                .orEmpty()
            out += TypeDecl(
                name = match.groupValues[2],
                isInterface = isInterface,
                isAbstract = ABSTRACT_BEFORE.containsMatchIn(before),
                supertypes = supertypes,
                path = path,
                line = lineOf(code, match.range.first),
            )
        }
        return out
    }

    /** Simple names in a supertype list: `Base(a), x.y.Plugin, Foo<Bar> by d` gives Base, Plugin, Foo. */
    fun supertypeNames(list: String): Set<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        val current = StringBuilder()
        for (ch in list) {
            when {
                ch == '(' || ch == '<' -> {
                    depth++
                    current.append(ch)
                }
                (ch == ')' || ch == '>') && depth > 0 -> {
                    depth--
                    current.append(ch)
                }
                ch == ',' && depth == 0 -> {
                    parts += current.toString()
                    current.clear()
                }
                else -> current.append(ch)
            }
        }
        parts += current.toString()
        return parts.mapNotNull { part ->
            val head = part.trim().substringBefore(" by ").substringBefore('(').substringBefore('<').trim()
            head.substringAfterLast('.').takeIf { it.isNotEmpty() && it.first().isUpperCase() }
        }.toSet()
    }

    fun lineOf(text: String, index: Int): Int {
        var line = 1
        for (i in 0 until minOf(index, text.length)) if (text[i] == '\n') line++
        return line
    }
}

/**
 * The plug-in types: `Plugin` and every interface or class that extends it, directly or through
 * another plug-in type. The root and the API interfaces come from the API modules, but a module
 * may add an abstract base class, so the closure runs over every declaration.
 */
internal object PluginTypes {
    const val ROOT: String = "Plugin"
    private const val MAX_ROUNDS = 64

    /** Every plug-in type name, the root included. */
    fun typeNames(declarations: List<TypeDecl>): Set<String> {
        val names = mutableSetOf(ROOT)
        repeat(MAX_ROUNDS) {
            val before = names.size
            for (decl in declarations) {
                if (decl.supertypes.any { it in names }) names += decl.name
            }
            if (names.size == before) return names
        }
        return names
    }

    /** The concrete plug-in classes and objects: plug-in types that are not interfaces or abstract. */
    fun implementations(declarations: List<TypeDecl>): Set<String> {
        val types = typeNames(declarations)
        return declarations.filter { it.name in types && !it.isInterface && !it.isAbstract }.map { it.name }.toSet()
    }
}
