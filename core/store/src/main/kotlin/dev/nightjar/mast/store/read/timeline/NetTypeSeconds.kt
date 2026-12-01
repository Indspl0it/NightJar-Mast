package dev.nightjar.mast.store.read.timeline

/**
 * Reads the `net_type_seconds` column of a minute rollup: a flat JSON object of network type keys to
 * whole seconds, for example `{"lte":42,"nr":18}`.
 *
 * The parser never throws. It accepts only that flat shape. A malformed text, a negative or
 * fractional number, or a key that is not a short lower-case word gives an empty map, so a broken
 * row adds no time. A minute holds at most 60 seconds per key, so a larger value is clamped.
 */
internal object NetTypeSeconds {

    private const val MAX_TEXT = 512
    private const val MAX_KEYS = 16
    private const val MAX_SECONDS_PER_MINUTE = 60L
    private val ENTRY = Regex("""\s*"([a-z0-9_]{1,16})"\s*:\s*(\d{1,9})\s*""")

    fun parse(text: String): Map<String, Long> {
        if (text.length > MAX_TEXT) return emptyMap()
        val body = text.trim()
        if (body.length < 2 || body.first() != '{' || body.last() != '}') return emptyMap()
        val inner = body.substring(1, body.length - 1)
        if (inner.isBlank()) return emptyMap()
        val parts = inner.split(',')
        if (parts.size > MAX_KEYS) return emptyMap()
        val out = LinkedHashMap<String, Long>()
        for (part in parts) {
            val match = ENTRY.matchEntire(part) ?: return emptyMap()
            val key = match.groupValues[1]
            val seconds = match.groupValues[2].toLong().coerceAtMost(MAX_SECONDS_PER_MINUTE)
            out[key] = (out[key] ?: 0L) + seconds
        }
        return out
    }
}
