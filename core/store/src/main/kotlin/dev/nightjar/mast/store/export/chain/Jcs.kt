package dev.nightjar.mast.store.export.chain

/**
 * JSON Canonicalization Scheme (RFC 8785) writer.
 *
 * Objects have no white space and their keys sorted by UTF-16 code units. Strings use the short
 * escapes for backspace, tab, line feed, form feed, carriage return, quote and backslash, and a
 * lower-case `\u00xx` escape for the other control characters. Every other character stays
 * literal. Numbers are integers and print in plain decimal.
 */
object Jcs {
    /** The canonical text of [value]. */
    fun serialize(value: JsonValue): String = StringBuilder().also { write(value, it) }.toString()

    /** The canonical text of [value] as UTF-8 bytes. */
    fun serializeToBytes(value: JsonValue): ByteArray = serialize(value).toByteArray(Charsets.UTF_8)

    private fun write(value: JsonValue, out: StringBuilder) {
        when (value) {
            JsonNull -> out.append("null")
            is JsonBool -> out.append(if (value.value) "true" else "false")
            is JsonInt -> out.append(value.value)
            is JsonString -> writeString(value.value, out)
            is JsonArray -> {
                out.append('[')
                value.items.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    write(item, out)
                }
                out.append(']')
            }
            is JsonObject -> {
                out.append('{')
                value.fields.keys.sorted().forEachIndexed { index, key ->
                    if (index > 0) out.append(',')
                    writeString(key, out)
                    out.append(':')
                    write(value.fields.getValue(key), out)
                }
                out.append('}')
            }
        }
    }

    private fun writeString(text: String, out: StringBuilder) {
        out.append('"')
        var index = 0
        while (index < text.length) {
            val c = text[index]
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\b' -> out.append("\\b")
                c == '\t' -> out.append("\\t")
                c == '\n' -> out.append("\\n")
                c == '\u000C' -> out.append("\\f")
                c == '\r' -> out.append("\\r")
                c < ' ' -> out.append("\\u00").append(HEX[c.code shr 4]).append(HEX[c.code and 0xF])
                c.isHighSurrogate() -> {
                    val next = text.getOrNull(index + 1)
                    require(next != null && next.isLowSurrogate()) { "String holds a lone surrogate" }
                    out.append(c).append(next)
                    index++
                }
                c.isLowSurrogate() -> throw IllegalArgumentException("String holds a lone surrogate")
                else -> out.append(c)
            }
            index++
        }
        out.append('"')
    }

    private const val HEX = "0123456789abcdef"
}
