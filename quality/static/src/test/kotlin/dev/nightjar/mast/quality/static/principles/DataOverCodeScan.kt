package dev.nightjar.mast.quality.static.principles

import dev.nightjar.mast.quality.static.structure.SourceTree
import dev.nightjar.mast.quality.static.structure.StructureFinding

/**
 * Data over code: device facts live in `:profiles` data files, not in `:core:*` or `:backend:*`
 * production code. Test code is not scanned.
 *
 * - An EFS path literal: a string literal that holds `/nv/item_files/`.
 * - An operator MCC/MNC table: three or more PLMN string literals (`"29945"`, `"299-45"`) in one
 *   file, or three or more `(mcc, mnc)` number pairs such as `Plmn(299, 45)`. The test PLMN
 *   `001-01` starts with 0 and never counts.
 * - A QRTR service number table: in a file that names QRTR, a map literal with three or more
 *   `name to number` pairs, or three or more enum entries with a number (`NAS(3)`).
 *
 * The table rules are heuristics. A finding names the file and line so a reviewer can judge it.
 */
internal object DataOverCodeScan {
    private val SCOPE = Regex("""^(core|backend)/.+/src/main/.+\.(kt|java)$""")
    private val STRING_LITERAL = Regex(""""((?:[^"\\\n]|\\.)*)"""")
    private val PLMN_LITERAL = Regex("""^[2-7]\d\d[-_ ]?\d\d\d?$""")
    private val PLMN_PAIR = Regex("""\b\w*\(\s*([2-7]\d\d)\s*,\s*(\d{2,3})\s*\)""")
    private val MAP_CALL = Regex("""\b(mapOf|hashMapOf|mutableMapOf|linkedMapOf|sortedMapOf)\s*\(""")
    private val NUMBER_PAIR = Regex(
        """(?:"[^"\n]*"|\b\w+)\s+to\s+(?:0x[0-9A-Fa-f]+|\d+)\b|\b(?:0x[0-9A-Fa-f]+|\d+)\s+to\s+(?:"|\w)""",
    )
    private val ENUM_NUMBER_ENTRY = Regex("""(?m)^\s*[A-Z][A-Z0-9_]*\s*\(\s*(0x[0-9A-Fa-f]+|\d+)\s*[,)]""")
    private val QRTR = Regex("""qrtr""", RegexOption.IGNORE_CASE)
    const val EFS_MARKER: String = "/nv/item_files/"

    const val TABLE_MIN: Int = 3

    fun inScope(path: String): Boolean = SCOPE.matches(path)

    fun findings(tree: SourceTree): List<StructureFinding> {
        val out = mutableListOf<StructureFinding>()
        for (path in tree.paths) {
            if (!inScope(path)) continue
            val code = KotlinTypes.code(tree, path) ?: continue
            out += scan(path, code)
        }
        return out
    }

    fun scan(path: String, code: String): List<StructureFinding> {
        val out = mutableListOf<StructureFinding>()
        val literals = STRING_LITERAL.findAll(code).toList()
        for (literal in literals) {
            if (EFS_MARKER in literal.groupValues[1]) {
                out += StructureFinding(
                    "$path:${KotlinTypes.lineOf(code, literal.range.first)}",
                    "holds the EFS path literal \"${literal.groupValues[1]}\". Move it to a :profiles data file",
                )
            }
        }
        val plmnLiterals = literals.filter { PLMN_LITERAL.matches(it.groupValues[1]) }
        if (plmnLiterals.size >= TABLE_MIN) {
            out += StructureFinding(
                "$path:${KotlinTypes.lineOf(code, plmnLiterals.first().range.first)}",
                "holds an operator MCC/MNC table (${plmnLiterals.size} PLMN literals). " +
                    "Move it to a :profiles data file",
            )
        }
        val plmnPairs = PLMN_PAIR.findAll(code).toList()
        if (plmnPairs.size >= TABLE_MIN) {
            out += StructureFinding(
                "$path:${KotlinTypes.lineOf(code, plmnPairs.first().range.first)}",
                "holds an operator MCC/MNC table (${plmnPairs.size} number pairs). Move it to a :profiles data file",
            )
        }
        if (QRTR.containsMatchIn(code)) out += qrtrTables(path, code)
        return out
    }

    private fun qrtrTables(path: String, code: String): List<StructureFinding> {
        val out = mutableListOf<StructureFinding>()
        for (call in MAP_CALL.findAll(code)) {
            val body = argumentsOf(code, call.range.last + 1)
            val pairs = NUMBER_PAIR.findAll(body).count()
            if (pairs >= TABLE_MIN) {
                out += StructureFinding(
                    "$path:${KotlinTypes.lineOf(code, call.range.first)}",
                    "holds a QRTR service number table ($pairs entries). Move it to a :profiles data file",
                )
            }
        }
        val entries = ENUM_NUMBER_ENTRY.findAll(code).toList()
        if (entries.size >= TABLE_MIN && Regex("""\benum\s+class\b""").containsMatchIn(code)) {
            out += StructureFinding(
                "$path:${KotlinTypes.lineOf(code, entries.first().range.first)}",
                "holds a QRTR service number table (${entries.size} enum entries). Move it to a :profiles data file",
            )
        }
        return out
    }

    /** The text inside the parentheses that open just before [start], at most 20,000 characters. */
    private fun argumentsOf(code: String, start: Int): String {
        var depth = 1
        var i = start
        val end = minOf(code.length, start + 20_000)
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
}
