package dev.nightjar.mast.correlation.rules

/**
 * Reads the small YAML subset that correlation rule files use. It never throws.
 *
 * Accepted:
 * - `key: value` lines at the top level;
 * - a `key:` line with no value, followed by `key: value` lines indented by spaces (one level only);
 * - plain values, or values in single or double quotes;
 * - blank lines and comments that start with `#` at the line start or after a space.
 *
 * Refused, with the line number: tabs, lists, deeper nesting, a duplicate key, a key that is not a
 * lower-case word, a nested block with no entry, a file over [MAX_CHARS] characters or
 * [MAX_LINES] lines. A refused file gives no rule: unknown never reads safe.
 */
internal object RuleYaml {

    const val MAX_CHARS: Int = 16 * 1024
    const val MAX_LINES: Int = 400
    private val KEY = Regex("[a-z][a-z0-9_]{0,63}")

    /** A parsed file: top-level scalars and one level of nested maps. */
    data class Document(val scalars: Map<String, String>, val maps: Map<String, Map<String, String>>) {
        val keys: Set<String> get() = scalars.keys + maps.keys
    }

    sealed interface Result {
        data class Ok(val document: Document) : Result

        data class Error(val line: Int, val message: String) : Result
    }

    fun parse(text: String): Result {
        if (text.length > MAX_CHARS) return Result.Error(0, "The file is longer than $MAX_CHARS characters.")
        val lines = text.lines()
        if (lines.size > MAX_LINES) return Result.Error(0, "The file has more than $MAX_LINES lines.")
        val scalars = LinkedHashMap<String, String>()
        val maps = LinkedHashMap<String, LinkedHashMap<String, String>>()
        var open: Pair<String, LinkedHashMap<String, String>>? = null
        for ((index, raw) in lines.withIndex()) {
            val number = index + 1
            if ('\t' in raw) return Result.Error(number, "Tabs are not allowed.")
            val line = stripComment(raw).trimEnd()
            if (line.isBlank()) continue
            val indent = line.length - line.trimStart().length
            val body = line.trimStart()
            if (body.startsWith("-")) return Result.Error(number, "Lists are not allowed.")
            val colon = body.indexOf(':')
            if (colon <= 0) return Result.Error(number, "Expected 'key: value'.")
            val key = body.substring(0, colon).trim()
            if (!KEY.matches(key)) return Result.Error(number, "The key '$key' is not a lower-case word.")
            val rest = body.substring(colon + 1).trim()
            if (indent == 0) {
                open?.let { (name, map) ->
                    if (map.isEmpty()) return Result.Error(number, "The block '$name' is empty.")
                }
                open = null
                if (key in scalars || key in maps) return Result.Error(number, "The key '$key' is repeated.")
                if (rest.isEmpty()) {
                    val map = LinkedHashMap<String, String>()
                    maps[key] = map
                    open = key to map
                } else {
                    scalars[key] = unquote(rest) ?: return Result.Error(number, "The value of '$key' is not valid.")
                }
            } else {
                val (_, map) = open ?: return Result.Error(number, "An indented line needs a block above it.")
                if (rest.isEmpty()) return Result.Error(number, "Only one level of nesting is allowed.")
                if (key in map) return Result.Error(number, "The key '$key' is repeated.")
                map[key] = unquote(rest) ?: return Result.Error(number, "The value of '$key' is not valid.")
            }
        }
        open?.let { (name, map) -> if (map.isEmpty()) return Result.Error(lines.size, "The block '$name' is empty.") }
        return Result.Ok(Document(scalars, maps))
    }

    private fun stripComment(line: String): String {
        var quote: Char? = null
        for ((i, c) in line.withIndex()) {
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '#' && (i == 0 || line[i - 1] == ' ') -> return line.substring(0, i)
            }
        }
        return line
    }

    /** The value without its quotes, or null when a quote is not closed or text follows it. */
    private fun unquote(value: String): String? {
        val first = value.first()
        if (first != '"' && first != '\'') {
            return if (value.contains('"') || value.contains('\'') || value.startsWith("{") || value.startsWith("[")) {
                null
            } else {
                value
            }
        }
        if (value.length < 2 || value.last() != first) return null
        val inner = value.substring(1, value.length - 1)
        return if (first in inner) null else inner
    }
}
