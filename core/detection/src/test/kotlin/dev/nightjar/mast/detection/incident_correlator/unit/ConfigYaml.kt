package dev.nightjar.mast.detection.incident_correlator.unit

import dev.nightjar.mast.detection.analyzers.support.moduleFile

/**
 * A reader for the YAML subset of the analyzer config files in `src/main/assets/analyzer-config`.
 * This module has no YAML library on its test class path, so the config conformance tests use this
 * small reader. It supports:
 *
 * - comments (`#` at the start of a line or after a space, outside quotes) and blank lines,
 * - block maps and block lists, nested by indentation,
 * - a list item that starts a block map (`- key: value` with more keys below it),
 * - one-line flow maps (`{ a: 1, b: [x, y] }`) and flow lists, nested,
 * - plain and double-quoted scalars.
 *
 * Anything else (block scalars, anchors, tabs, a key twice in one map, a flow value that does not
 * end on its line) fails with a message that names the line, so a config file never reads wrong
 * without notice. Every scalar stays text; the tests convert it.
 */
internal object ConfigYaml {
    /** The parsed config file `analyzer-config/<name>.yaml` of this module. */
    fun read(name: String): Map<String, Any> = parse(text(name))

    /** The text of the config file `analyzer-config/<name>.yaml` of this module. */
    fun text(name: String): String = moduleFile("src/main/assets/analyzer-config/$name.yaml").readText()

    /** Parses [text]. The top level must be a map. */
    @Suppress("UNCHECKED_CAST")
    fun parse(text: String): Map<String, Any> {
        val lines = text.lines().mapIndexedNotNull { index, raw -> Line.of(index + 1, raw) }
        if (lines.isEmpty()) throw ConfigYamlException(0, "the file has no content")
        val reader = BlockReader(lines)
        val root = reader.block(lines.first().indent)
        if (reader.pos != lines.size) throw ConfigYamlException(lines[reader.pos].number, "unexpected indentation")
        return root as? Map<String, Any> ?: throw ConfigYamlException(lines.first().number, "the top level is not a map")
    }

    private class Line(val number: Int, val indent: Int, val content: String) {
        companion object {
            fun of(number: Int, raw: String): Line? {
                if ('\t' in raw) throw ConfigYamlException(number, "tabs are not allowed")
                val content = stripComment(raw, number).trimEnd()
                if (content.isBlank()) return null
                val indent = content.length - content.trimStart().length
                return Line(number, indent, content.trim())
            }
        }
    }

    private class BlockReader(private val lines: List<Line>) {
        var pos = 0

        fun block(indent: Int): Any {
            val first = lines[pos]
            return if (isItem(first.content)) list(indent) else map(indent, null)
        }

        private fun list(indent: Int): List<Any> {
            val out = ArrayList<Any>()
            while (pos < lines.size && lines[pos].indent == indent && isItem(lines[pos].content)) {
                val line = lines[pos]
                val rest = line.content.removePrefix("-").trimStart()
                pos++
                when {
                    rest.isEmpty() -> {
                        if (pos >= lines.size || lines[pos].indent <= indent) {
                            throw ConfigYamlException(line.number, "an empty list item")
                        }
                        out += block(lines[pos].indent)
                    }
                    startsBlockMap(rest) -> {
                        // The item starts a block map. Its first key is on this line, two columns in.
                        val itemIndent = indent + (line.content.length - rest.length)
                        out += map(itemIndent, Line(line.number, itemIndent, rest))
                    }
                    else -> out += FlowParser(rest, line.number).parseWhole()
                }
            }
            return out
        }

        private fun map(indent: Int, firstLine: Line?): Map<String, Any> {
            val out = LinkedHashMap<String, Any>()
            var pending = firstLine
            while (true) {
                val line = pending ?: lines.getOrNull(pos)?.takeIf { it.indent == indent && !isItem(it.content) } ?: break
                if (pending == null) pos++
                pending = null
                val colon = keyColon(line.content) ?: throw ConfigYamlException(line.number, "a map entry needs \"key: value\"")
                val key = line.content.substring(0, colon).trim()
                if (key.isEmpty()) throw ConfigYamlException(line.number, "an empty key")
                if (key in out) throw ConfigYamlException(line.number, "the key \"$key\" comes twice")
                val rest = line.content.substring(colon + 1).trim()
                out[key] = if (rest.isEmpty()) {
                    val next = lines.getOrNull(pos)
                    if (next == null || next.indent <= indent) throw ConfigYamlException(line.number, "\"$key\" has no value")
                    block(next.indent)
                } else {
                    if (rest.startsWith("|") || rest.startsWith(">") || rest.startsWith("&") || rest.startsWith("*")) {
                        throw ConfigYamlException(line.number, "block scalars, anchors and aliases are not supported")
                    }
                    FlowParser(rest, line.number).parseWhole()
                }
            }
            if (pos < lines.size && lines[pos].indent > indent) {
                throw ConfigYamlException(lines[pos].number, "unexpected indentation")
            }
            return out
        }

        private fun isItem(content: String): Boolean = content == "-" || content.startsWith("- ")

        private fun startsBlockMap(rest: String): Boolean =
            !rest.startsWith("{") && !rest.startsWith("[") && !rest.startsWith("\"") && keyColon(rest) != null
    }

    /** The index of the colon that ends a block map key, or null when [content] has none. */
    private fun keyColon(content: String): Int? {
        if (content.startsWith("\"") || content.startsWith("{") || content.startsWith("[")) return null
        for (i in content.indices) {
            if (content[i] != ':') continue
            if (i == content.length - 1 || content[i + 1] == ' ') return i
        }
        return null
    }

    private fun stripComment(raw: String, number: Int): String {
        var inQuote = false
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                c == '\\' && inQuote -> i++
                c == '"' -> inQuote = !inQuote
                c == '#' && !inQuote && (i == 0 || raw[i - 1] == ' ') -> return raw.substring(0, i)
            }
            i++
        }
        if (inQuote) throw ConfigYamlException(number, "a quoted text does not end on its line")
        return raw
    }

    private class FlowParser(private val text: String, private val number: Int) {
        private var i = 0

        fun parseWhole(): Any {
            val value = value(topLevel = true)
            skipSpaces()
            if (i != text.length) fail("unexpected text after the value")
            return value
        }

        private fun value(topLevel: Boolean): Any {
            skipSpaces()
            return when (text.getOrNull(i)) {
                null -> fail("a value is missing")
                '{' -> flowMap()
                '[' -> flowList()
                '"' -> quoted()
                else -> plain(topLevel)
            }
        }

        private fun flowMap(): Map<String, Any> {
            i++
            val out = LinkedHashMap<String, Any>()
            skipSpaces()
            if (peek() == '}') {
                i++
                return out
            }
            while (true) {
                skipSpaces()
                val start = i
                while (i < text.length && text[i] != ':' && text[i] != ',' && text[i] != '}') i++
                if (peek() != ':') fail("a flow map entry needs \"key: value\"")
                val key = text.substring(start, i).trim()
                if (key.isEmpty()) fail("an empty key")
                if (key in out) fail("the key \"$key\" comes twice")
                i++
                out[key] = value(topLevel = false)
                skipSpaces()
                when (peek()) {
                    ',' -> i++
                    '}' -> {
                        i++
                        return out
                    }
                    else -> fail("a flow map does not end on its line")
                }
            }
        }

        private fun flowList(): List<Any> {
            i++
            val out = ArrayList<Any>()
            skipSpaces()
            if (peek() == ']') {
                i++
                return out
            }
            while (true) {
                out += value(topLevel = false)
                skipSpaces()
                when (peek()) {
                    ',' -> i++
                    ']' -> {
                        i++
                        return out
                    }
                    else -> fail("a flow list does not end on its line")
                }
            }
        }

        private fun quoted(): String {
            i++
            val out = StringBuilder()
            while (i < text.length) {
                val c = text[i++]
                when (c) {
                    '"' -> return out.toString()
                    '\\' -> {
                        val next = text.getOrNull(i++) ?: fail("a quoted text ends with a backslash")
                        out.append(
                            when (next) {
                                'n' -> '\n'
                                't' -> '\t'
                                '"', '\\', '/' -> next
                                else -> fail("the escape \\$next is not supported")
                            },
                        )
                    }
                    else -> out.append(c)
                }
            }
            fail("a quoted text does not end on its line")
        }

        private fun plain(topLevel: Boolean): String {
            val start = i
            while (i < text.length && (topLevel || text[i] !in ",}]")) i++
            val value = text.substring(start, i).trim()
            if (value.isEmpty()) fail("a value is missing")
            if (topLevel && (value.contains(": ") || value.endsWith(":"))) fail("a nested map needs its own line")
            return value
        }

        private fun peek(): Char? = text.getOrNull(i)

        private fun skipSpaces() {
            while (i < text.length && text[i] == ' ') i++
        }

        private fun fail(message: String): Nothing = throw ConfigYamlException(number, message)
    }
}

/** A config file that this reader cannot read. [line] is 1-based, or 0 for the whole file. */
internal class ConfigYamlException(val line: Int, message: String) : IllegalArgumentException("line $line: $message")

/** Typed access to a parsed config value. Each function fails the test with the path on a wrong type. */
internal fun Map<String, Any>.text(key: String): String =
    this[key] as? String ?: throw AssertionError("\"$key\" is not a single value: ${this[key]}")

internal fun Map<String, Any>.int(key: String): Int =
    text(key).toIntOrNull() ?: throw AssertionError("\"$key\" is not a whole number: ${this[key]}")

internal fun Map<String, Any>.double(key: String): Double =
    text(key).toDoubleOrNull() ?: throw AssertionError("\"$key\" is not a number: ${this[key]}")

internal fun Map<String, Any>.bool(key: String): Boolean = when (text(key)) {
    "true" -> true
    "false" -> false
    else -> throw AssertionError("\"$key\" is not true or false: ${this[key]}")
}

@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any>.list(key: String): List<Any> =
    this[key] as? List<Any> ?: throw AssertionError("\"$key\" is not a list: ${this[key]}")

internal fun Map<String, Any>.texts(key: String): List<String> =
    list(key).map { it as? String ?: throw AssertionError("an item of \"$key\" is not a single value: $it") }

@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any>.map(key: String): Map<String, Any> =
    this[key] as? Map<String, Any> ?: throw AssertionError("\"$key\" is not a map: ${this[key]}")

@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any>.maps(key: String): List<Map<String, Any>> =
    list(key).map { it as? Map<String, Any> ?: throw AssertionError("an item of \"$key\" is not a map: $it") }

/** The resource name of a `@string/<name>` or `@plurals/<name>` reference. */
internal fun resourceRef(value: String, type: String = "string"): String {
    val prefix = "@$type/"
    if (!value.startsWith(prefix)) throw AssertionError("\"$value\" is not a $prefix reference")
    return value.removePrefix(prefix)
}

/** The resource names of the given [type] (`string` or `plurals`) in `strings_<name>.xml`. */
internal fun resourceNames(name: String, type: String = "string"): Set<String> {
    val xml = moduleFile("src/main/res/values/strings_$name.xml").readText()
    return Regex("<$type\\s+name=\"([a-z0-9_]+)\"").findAll(xml).map { it.groupValues[1] }.toSet()
}

/** The English text of each string resource in `strings_<name>.xml`, by name. */
internal fun stringTexts(name: String): Map<String, String> {
    val xml = moduleFile("src/main/res/values/strings_$name.xml").readText()
    return Regex("<string\\s+name=\"([a-z0-9_]+)\"[^>]*>([^<]*)</string>").findAll(xml)
        .associate { it.groupValues[1] to it.groupValues[2] }
}
