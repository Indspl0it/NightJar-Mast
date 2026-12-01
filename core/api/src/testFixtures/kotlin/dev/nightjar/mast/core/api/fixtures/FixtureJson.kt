package dev.nightjar.mast.core.api.fixtures

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

/**
 * Reads and writes fixture JSON lines with kotlinx.serialization.json.
 *
 * Before the library parses a line, a short scan refuses what the library lets through: duplicate
 * keys in one object, raw control characters in strings and nesting deeper than [MAX_DEPTH]. After
 * the parse, each value must be a strict JSON value: unquoted words other than `true`, `false` and
 * `null`, numbers with leading zeros and lone surrogates in strings are refused.
 */
internal object FixtureJson {
    const val MAX_DEPTH: Int = 64

    private val JSON_NUMBER = Regex("^-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][-+]?[0-9]+)?$")

    /** Parses one JSON value. Throws [ValueProblem] when [text] is not valid JSON. */
    fun parse(text: String): FixtureValue {
        checkStructure(text)
        val element = try {
            Json.parseToJsonElement(text)
        } catch (e: IllegalArgumentException) {
            // SerializationException is an IllegalArgumentException. Keep the first line only: the
            // library adds hints on more lines.
            throw ValueProblem(e.message?.lineSequence()?.firstOrNull()?.ifBlank { null } ?: "not valid JSON")
        }
        return toValue(element)
    }

    /** Writes [value] as compact JSON on one line. */
    fun write(value: FixtureValue): String = toElement(value).toString()

    /** Writes [text] as one quoted JSON string, with JSON escapes. */
    fun quote(text: String): String = JsonPrimitive(text).toString()

    // -----------------------------------------------------------------------------------------
    // Scan before the parse.

    private fun checkStructure(text: String) {
        // One entry per open container: the keys seen so far for an object, null for an array.
        val open = ArrayList<HashSet<String>?>()
        var i = 0
        while (i < text.length) {
            when (val ch = text[i]) {
                '{', '[' -> {
                    if (open.size >= MAX_DEPTH) throw ValueProblem("nesting deeper than $MAX_DEPTH at column ${i + 1}")
                    open.add(if (ch == '{') HashSet() else null)
                    i++
                }
                '}', ']' -> {
                    if (open.isNotEmpty()) open.removeAt(open.size - 1)
                    i++
                }
                '"' -> {
                    // An unclosed string is a syntax error. The parse reports it.
                    val end = stringEnd(text, i) ?: return
                    for (j in i + 1 until end - 1) {
                        if (text[j] < ' ') throw ValueProblem("raw control character in a string at column ${j + 1}")
                    }
                    val keys = open.lastOrNull()
                    if (keys != null && nextNonSpace(text, end) == ':') {
                        val key = decodeString(text.substring(i, end))
                        if (key != null && !keys.add(key)) {
                            throw ValueProblem("duplicate key \"$key\" at column ${i + 1}")
                        }
                    }
                    i = end
                }
                else -> i++
            }
        }
    }

    /** The index after the closing quote of the string that starts at [start], or null when it is not closed. */
    private fun stringEnd(text: String, start: Int): Int? {
        var j = start + 1
        while (j < text.length) {
            when (text[j]) {
                '\\' -> j += 2
                '"' -> return j + 1
                else -> j++
            }
        }
        return null
    }

    private fun nextNonSpace(text: String, from: Int): Char? {
        var j = from
        while (j < text.length) {
            val ch = text[j]
            if (ch != ' ' && ch != '\t' && ch != '\n' && ch != '\r') return ch
            j++
        }
        return null
    }

    /** Decodes one quoted JSON string with its escapes, or null when the escapes are not valid. */
    private fun decodeString(quoted: String): String? = try {
        (Json.parseToJsonElement(quoted) as? JsonPrimitive)?.takeIf { it.isString }?.content
    } catch (_: SerializationException) {
        null
    }

    // -----------------------------------------------------------------------------------------
    // Conversion.

    private fun toValue(element: JsonElement): FixtureValue = when (element) {
        JsonNull -> FixtureValue.Null
        is JsonPrimitive -> primitive(element)
        is JsonArray -> FixtureValue.Arr(element.map { toValue(it) })
        is JsonObject -> FixtureValue.Obj(
            element.entries.associateTo(LinkedHashMap()) { (k, v) -> checkText(k) to toValue(v) },
        )
    }

    private fun primitive(element: JsonPrimitive): FixtureValue {
        val content = element.content
        if (element.isString) return FixtureValue.Str(checkText(content))
        return when {
            content == "true" -> FixtureValue.Bool(true)
            content == "false" -> FixtureValue.Bool(false)
            content == "null" -> FixtureValue.Null
            JSON_NUMBER.matches(content) -> FixtureValue.Num(content)
            else -> throw ValueProblem("not a JSON value: $content")
        }
    }

    /** Returns [text] when every surrogate in it is part of a pair. */
    private fun checkText(text: String): String {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) {
                    throw ValueProblem("lone surrogate in a string")
                }
                i += 2
            } else {
                if (ch.isLowSurrogate()) throw ValueProblem("lone surrogate in a string")
                i++
            }
        }
        return text
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun toElement(value: FixtureValue): JsonElement = when (value) {
        FixtureValue.Null -> JsonNull
        is FixtureValue.Bool -> JsonPrimitive(value.value)
        is FixtureValue.Num -> {
            require(JSON_NUMBER.matches(value.text)) { "Not a JSON number: ${value.text}" }
            JsonUnquotedLiteral(value.text)
        }
        is FixtureValue.Str -> JsonPrimitive(value.value)
        is FixtureValue.Arr -> JsonArray(value.items.map { toElement(it) })
        is FixtureValue.Obj -> JsonObject(
            value.fields.entries.associateTo(LinkedHashMap()) { (k, v) -> k to toElement(v) },
        )
    }
}
