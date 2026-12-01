package dev.nightjar.mast.dal.registry.probe.draft

import dev.nightjar.mast.dal.registry.lint.JsonArray
import dev.nightjar.mast.dal.registry.lint.JsonBoolean
import dev.nightjar.mast.dal.registry.lint.JsonNull
import dev.nightjar.mast.dal.registry.lint.JsonNumber
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonString
import dev.nightjar.mast.dal.registry.lint.JsonValue
import dev.nightjar.mast.dal.registry.probe.checks.ProbeReportJson

/** Builds and writes the JSON of the draft. Keys keep their insertion order. */
internal object DraftJson {
    fun obj(vararg members: Pair<String, JsonValue>): JsonObject = JsonObject(linkedMapOf(*members))

    fun obj(members: Map<String, JsonValue>): JsonObject = JsonObject(LinkedHashMap(members))

    fun arr(items: List<JsonValue>): JsonArray = JsonArray(items.toList())

    fun str(value: String): JsonString = JsonString(value)

    fun strOrNull(value: String?): JsonValue = value?.let(::JsonString) ?: JsonNull

    fun num(value: Long): JsonNumber = JsonNumber(value.toString())

    fun bool(value: Boolean): JsonBoolean = JsonBoolean(value)

    fun boolOrNull(value: Boolean?): JsonValue = value?.let(::JsonBoolean) ?: JsonNull

    fun strings(values: List<String>): JsonArray = JsonArray(values.map(::JsonString))

    /** The text of [value] with two-space indentation and a final line break. */
    fun write(value: JsonValue): String = StringBuilder().also { write(it, value, 0) }.append('\n').toString()

    private fun write(out: StringBuilder, value: JsonValue, indent: Int) {
        when (value) {
            is JsonObject -> {
                if (value.members.isEmpty()) {
                    out.append("{}")
                    return
                }
                out.append("{\n")
                value.members.entries.forEachIndexed { i, (key, member) ->
                    pad(out, indent + 1)
                    out.append(ProbeReportJson.str(key)).append(": ")
                    write(out, member, indent + 1)
                    if (i < value.members.size - 1) out.append(',')
                    out.append('\n')
                }
                pad(out, indent)
                out.append('}')
            }

            is JsonArray -> {
                if (value.items.isEmpty()) {
                    out.append("[]")
                    return
                }
                out.append("[\n")
                value.items.forEachIndexed { i, item ->
                    pad(out, indent + 1)
                    write(out, item, indent + 1)
                    if (i < value.items.size - 1) out.append(',')
                    out.append('\n')
                }
                pad(out, indent)
                out.append(']')
            }

            is JsonString -> out.append(ProbeReportJson.str(value.value))

            is JsonNumber -> out.append(value.text)

            is JsonBoolean -> out.append(value.value)

            JsonNull -> out.append("null")
        }
    }

    private fun pad(out: StringBuilder, indent: Int) {
        repeat(indent) { out.append("  ") }
    }
}
