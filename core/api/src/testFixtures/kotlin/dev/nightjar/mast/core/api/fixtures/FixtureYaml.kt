package dev.nightjar.mast.core.api.fixtures

import com.charleskorn.kaml.AnchorsAndAliases
import com.charleskorn.kaml.EmptyYamlDocumentException
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlException
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlTaggedNode

/** A YAML problem at a 1-based line. Line 0 means the line is not known. */
internal class YamlProblem(val line: Int, message: String) : Exception(message)

/** The 1-based line where [this] node starts. */
internal val YamlNode.line: Int get() = path.endLocation.line

/**
 * Reads fixture YAML with the kaml node API and writes it as block YAML.
 *
 * The reader refuses duplicate keys (kaml does this), anchors and aliases, tags, and nesting deeper
 * than about [MAX_DEPTH] levels. A scalar keeps its text: the caller reads it as the type that the
 * field needs, so `version: 1` and `version: "1"` give the same value.
 */
internal object FixtureYaml {
    const val MAX_DEPTH: Int = 64

    private val yaml = Yaml(
        configuration = YamlConfiguration(
            anchorsAndAliases = AnchorsAndAliases.Forbidden,
            codePointLimit = FixtureFiles.MAX_TEXT_BYTES,
        ),
    )

    /** Parses [text]. An empty document gives null. Throws [YamlProblem] when the text is not valid. */
    fun parse(text: String): YamlNode? {
        checkDepth(text)
        val node = try {
            yaml.parseToYamlNode(text)
        } catch (_: EmptyYamlDocumentException) {
            return null
        } catch (e: YamlException) {
            throw YamlProblem(e.line, e.message?.lineSequence()?.firstOrNull()?.ifBlank { null } ?: "not valid YAML")
        } catch (e: IllegalArgumentException) {
            // A SerializationException that is not a YamlException has no location.
            throw YamlProblem(0, e.message?.lineSequence()?.firstOrNull()?.ifBlank { null } ?: "not valid YAML")
        }
        refuseTags(node)
        return node
    }

    private fun refuseTags(node: YamlNode) {
        when (node) {
            is YamlTaggedNode -> throw YamlProblem(node.line, "tags are not supported in fixture YAML")
            is YamlMap -> node.entries.values.forEach { refuseTags(it) }
            is YamlList -> node.items.forEach { refuseTags(it) }
            else -> Unit
        }
    }

    /**
     * Refuses text that nests deeper than [MAX_DEPTH] before kaml reads it, so a deep file cannot
     * overflow the stack. The depth of a line is an estimate: half its indentation, plus each
     * leading `- `, plus the open flow brackets. It can count too high, never much too low.
     */
    private fun checkDepth(text: String) {
        var flow = 0
        text.split('\n').forEachIndexed { index, raw ->
            val indent = raw.length - raw.trimStart(' ').length
            var i = indent
            var dashes = 0
            while (i + 1 < raw.length && raw[i] == '-' && raw[i + 1] == ' ') {
                dashes++
                i += 2
                while (i < raw.length && raw[i] == ' ') i++
            }
            var deepest = flow
            var quote: Char? = null
            var j = i
            while (j < raw.length) {
                val ch = raw[j]
                when {
                    quote == '"' && ch == '\\' -> j++
                    quote != null -> if (ch == quote) quote = null
                    ch == '"' || ch == '\'' -> quote = ch
                    ch == '#' && (j == 0 || raw[j - 1] == ' ' || raw[j - 1] == '\t') -> j = raw.length
                    ch == '[' || ch == '{' -> {
                        flow++
                        if (flow > deepest) deepest = flow
                    }
                    ch == ']' || ch == '}' -> if (flow > 0) flow--
                }
                j++
            }
            if (indent / 2 + dashes + deepest > MAX_DEPTH) {
                throw YamlProblem(index + 1, "nesting deeper than $MAX_DEPTH")
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Writer.

    private val PLAIN_SAFE = Regex("^[A-Za-z_][A-Za-z0-9_.-]*$")

    /** Words that a YAML reader can take as null or as a boolean. The writer quotes them. */
    private val RESERVED = setOf("null", "Null", "NULL", "true", "True", "TRUE", "false", "False", "FALSE")

    /** Writes [value] (an object) as block YAML. */
    fun write(value: FixtureValue.Obj): String = StringBuilder().also { writeMapping(value, 0, it) }.toString()

    private fun writeMapping(obj: FixtureValue.Obj, indent: Int, out: StringBuilder) {
        val pad = " ".repeat(indent)
        for ((key, item) in obj.fields) {
            out.append(pad).append(scalarText(FixtureValue.Str(key))).append(':')
            writeValueAfterKey(item, indent, out)
        }
    }

    private fun writeValueAfterKey(item: FixtureValue, indent: Int, out: StringBuilder) {
        when {
            item is FixtureValue.Obj && item.fields.isNotEmpty() -> {
                out.append('\n')
                writeMapping(item, indent + 2, out)
            }
            item is FixtureValue.Arr && item.items.any { it is FixtureValue.Obj || it is FixtureValue.Arr } -> {
                out.append('\n')
                writeSeq(item, indent + 2, out)
            }
            else -> out.append(' ').append(flowText(item)).append('\n')
        }
    }

    private fun writeSeq(arr: FixtureValue.Arr, indent: Int, out: StringBuilder) {
        val pad = " ".repeat(indent)
        for (item in arr.items) {
            when {
                item is FixtureValue.Obj && item.fields.isNotEmpty() -> {
                    var first = true
                    for ((key, value) in item.fields) {
                        out.append(if (first) "$pad- " else "$pad  ")
                        out.append(scalarText(FixtureValue.Str(key))).append(':')
                        writeValueAfterKey(value, indent + 2, out)
                        first = false
                    }
                }
                item is FixtureValue.Arr && item.items.any { it is FixtureValue.Obj || it is FixtureValue.Arr } -> {
                    out.append(pad).append("-\n")
                    writeSeq(item, indent + 2, out)
                }
                else -> out.append(pad).append("- ").append(flowText(item)).append('\n')
            }
        }
    }

    private fun flowText(value: FixtureValue): String = when (value) {
        is FixtureValue.Arr -> value.items.joinToString(", ", "[", "]") { flowText(it) }
        is FixtureValue.Obj -> value.fields.entries.joinToString(", ", "{", "}") { (k, v) ->
            "${scalarText(FixtureValue.Str(k))}: ${flowText(v)}"
        }
        else -> scalarText(value)
    }

    /**
     * One scalar. Text is plain only when it is a simple name that no reader takes as another
     * type. Other text is a double-quoted string with JSON escapes, which is valid YAML.
     */
    private fun scalarText(value: FixtureValue): String = when (value) {
        FixtureValue.Null -> "null"
        is FixtureValue.Bool -> value.value.toString()
        is FixtureValue.Num -> value.text
        is FixtureValue.Str -> {
            val plainOk = PLAIN_SAFE.matches(value.value) && value.value !in RESERVED
            if (plainOk) value.value else FixtureJson.quote(value.value)
        }
        is FixtureValue.Arr, is FixtureValue.Obj -> flowText(value)
    }
}
