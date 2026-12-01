package dev.nightjar.mast.quality.static.arc

import dev.nightjar.mast.quality.static.hardban.SourceText
import dev.nightjar.mast.quality.static.structure.JournalRecoveryGate
import dev.nightjar.mast.quality.static.structure.SourceTree
import dev.nightjar.mast.quality.static.structure.StructureFinding

/**
 * Only the reconciler path changes the phone: the action plug-ins in `:core:enforcement` and the
 * OEM actions call mutating DAL methods. No other component does.
 *
 * A mutating DAL method is a method of a provider interface in `:dal:api` that takes a journal
 * transaction (`TxnId`) parameter. The set comes from the interfaces, so a new control method is
 * covered without a change here.
 *
 * A call is `.method(` in production code of a file that also names the provider interface, so
 * a stream `write(` in a file without `NvStore` is not a call. The DAL layer itself (`:dal:*`,
 * `:backend:*`), `:core:enforcement`, `:oem:*` and test code are allowed. A file that implements
 * the provider interface may forward to another instance of it (a delegating provider).
 */
internal object MutatingCallScan {
    private val PROVIDER_FILE = Regex("""^dal/api/src/main/kotlin/.+/provider/.+\.kt$""")
    private val INTERFACE = Regex("""\binterface\s+([A-Z]\w*)""")
    private val FUNCTION = Regex("""\bfun\s+([a-z]\w*)\s*\(""")
    private val ALLOWED_PREFIXES =
        listOf("dal/", "backend/", "core/enforcement/", "oem/", "build-logic/", "quality/tests/")

    /** One mutating method: the provider interface and the method name. */
    data class Method(val provider: String, val name: String)

    fun mutatingMethods(tree: SourceTree): Set<Method> {
        val out = mutableSetOf<Method>()
        for (path in tree.paths) {
            if (!PROVIDER_FILE.matches(path)) continue
            val code = tree.read(path)?.let { SourceText.stripComments(it) } ?: continue
            val interfaces = INTERFACE.findAll(code).toList()
            for (fn in FUNCTION.findAll(code)) {
                val owner = interfaces.lastOrNull { it.range.first < fn.range.first } ?: continue
                val params = parameters(code, fn.range.last + 1)
                if (Regex("""\bTxnId\b""").containsMatchIn(params)) {
                    out += Method(owner.groupValues[1], fn.groupValues[1])
                }
            }
        }
        return out
    }

    private fun parameters(code: String, start: Int): String {
        var depth = 1
        var i = start
        val end = minOf(code.length, start + 2_000)
        while (i < end) {
            when (code[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return code.substring(start, i)
                }
            }
            i++
        }
        return code.substring(start, end)
    }

    fun allowed(path: String): Boolean = ALLOWED_PREFIXES.any { path.startsWith(it) }

    fun findings(tree: SourceTree, methods: Set<Method>): List<StructureFinding> {
        val findings = mutableListOf<StructureFinding>()
        val byProvider = methods.groupBy { it.provider }
        for (path in tree.paths) {
            if ("/src/main/" !in path || !(path.endsWith(".kt") || path.endsWith(".java")) || allowed(path)) continue
            val text = tree.read(path) ?: continue
            if (byProvider.keys.none { text.contains(it) }) continue
            val code = SourceText.stripComments(text)
            val implemented = implementedTypes(code)
            for ((provider, list) in byProvider) {
                if (!Regex("""\b${Regex.escape(provider)}\b""").containsMatchIn(code)) continue
                if (provider in implemented) continue
                for (method in list) {
                    for (call in Regex("""\.${Regex.escape(method.name)}\s*\(""").findAll(code)) {
                        findings += StructureFinding(
                            "$path:${lineOf(code, call.range.first)}",
                            "calls the mutating method $provider.${method.name}. " +
                                "Only enforcement actions and OEM actions may",
                        )
                    }
                }
            }
        }
        return findings
    }

    /** The simple names in the supertype lists of the classes and objects in [code]. */
    private fun implementedTypes(code: String): Set<String> {
        val out = mutableSetOf<String>()
        for (decl in Regex("""\b(class|object)\s+[A-Z]\w*""").findAll(code)) {
            val list = JournalRecoveryGate.supertypeList(code, decl.range.last + 1) ?: continue
            Regex("""([A-Z]\w*)\s*(\(|,|\{|\bby\b|$)""").findAll(list).forEach { out += it.groupValues[1] }
        }
        return out
    }

    private fun lineOf(text: String, index: Int): Int {
        var line = 1
        for (i in 0 until minOf(index, text.length)) if (text[i] == '\n') line++
        return line
    }
}
