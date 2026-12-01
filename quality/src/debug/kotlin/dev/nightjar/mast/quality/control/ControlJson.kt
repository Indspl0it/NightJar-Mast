package dev.nightjar.mast.quality.control

/**
 * A small JSON writer for the control dump, with identifier masking. Pure Kotlin, so it runs in
 * unit tests without the Android JSON classes.
 *
 * Values: null, Boolean, Int, Long, Double, String, Map with String keys, List, and [Raw] for an
 * object that is already JSON. Any other type is written as its masked text.
 *
 * Masking: every string value and key goes through [mask]. A run of 6 or more digits (an IMSI,
 * an IMEI, a phone number or a cell ID) keeps only its last 4 digits, for example
 * `***...0001`. The dump holds states and counters, so masking is a second line of defence.
 */
public object ControlJson {
    /** JSON text that is written as is. */
    public data class Raw(val json: String)

    private const val MAX_DEPTH = 16
    private const val KEEP_DIGITS = 4
    private val LONG_DIGIT_RUN = Regex("""\d{6,}""")

    public fun obj(vararg pairs: Pair<String, Any?>): String = write(linkedMapOf(*pairs))

    public fun write(value: Any?): String = StringBuilder().also { append(it, value, 0) }.toString()

    public fun mask(text: String): String =
        LONG_DIGIT_RUN.replace(text) { "***..." + it.value.takeLast(KEEP_DIGITS) }

    private fun append(out: StringBuilder, value: Any?, depth: Int) {
        require(depth <= MAX_DEPTH) { "The dump is nested too deep" }
        when (value) {
            null -> out.append("null")
            is Raw -> out.append(value.json)
            is Boolean -> out.append(value)
            is Int, is Long -> out.append(value)
            is Double -> out.append(if (value.isFinite()) value.toString() else "null")
            is String -> appendString(out, mask(value))
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, item) in value) {
                    if (!first) out.append(',')
                    first = false
                    appendString(out, mask(key.toString()))
                    out.append(':')
                    append(out, item, depth + 1)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                value.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    append(out, item, depth + 1)
                }
                out.append(']')
            }
            else -> appendString(out, mask(value.toString()))
        }
    }

    private fun appendString(out: StringBuilder, text: String) {
        out.append('"')
        for (c in text) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c < ' ' -> out.append("\\u").append(c.code.toString(HEX).padStart(UNICODE_DIGITS, '0'))
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    private const val HEX = 16
    private const val UNICODE_DIGITS = 4
}
