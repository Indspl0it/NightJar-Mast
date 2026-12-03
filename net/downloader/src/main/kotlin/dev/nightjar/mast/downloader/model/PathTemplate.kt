package dev.nightjar.mast.downloader.model

/** The kind of value a template placeholder accepts. Only values that cannot carry a host, a path break or a query. */
public enum class PlaceholderKind(internal val regexSource: String) {
    /** Decimal digits only, 1 to 10 characters. */
    Digits("[0-9]{1,10}"),

    /** A version label: starts with a letter or digit, then letters, digits, dot, underscore or hyphen. Up to 32 characters. */
    Version("[0-9A-Za-z][0-9A-Za-z._-]{0,31}"),

    /** A region id: lower-case letters, digits and inner hyphens, 1 to 48 characters. */
    Slug("[a-z0-9]([a-z0-9-]{0,46}[a-z0-9])?"),
    ;

    /** True when [value] is fully valid for this kind. */
    public fun accepts(value: String): Boolean = Regex(regexSource).matches(value)

    internal companion object {
        fun fromName(name: String): PlaceholderKind? = when (name) {
            "digits" -> Digits
            "version" -> Version
            "slug" -> Slug
            else -> null
        }
    }
}

/** A path template such as `/tiles/{zoom:digits}/{x:digits}.pbf`. Built only by [parse]. */
public class PathTemplate private constructor(
    /** The template text as written in the allow-list. */
    public val text: String,
    private val parts: List<Part>,
) {
    private sealed interface Part {
        data class Literal(val value: String) : Part
        data class Slot(val name: String, val kind: PlaceholderKind) : Part
    }

    /** Placeholder names in order of appearance. */
    public val placeholderNames: List<String> = parts.filterIsInstance<Part.Slot>().map { it.name }

    private val matcher: Regex = Regex(
        parts.joinToString(separator = "", prefix = "^", postfix = "\$") { part ->
            when (part) {
                is Part.Literal -> Regex.escape(part.value)
                is Part.Slot -> "(?:" + part.kind.regexSource + ")"
            }
        },
    )

    /**
     * Fills the template. Returns null when a placeholder has no value, a value is not valid for
     * its kind, or [values] holds a name the template does not have.
     */
    public fun fill(values: Map<String, String>): String? {
        if (values.keys != placeholderNames.toSet()) return null
        val out = StringBuilder()
        for (part in parts) {
            when (part) {
                is Part.Literal -> out.append(part.value)

                is Part.Slot -> {
                    val value = values[part.name] ?: return null
                    if (!part.kind.accepts(value)) return null
                    out.append(value)
                }
            }
        }
        return out.toString()
    }

    /** True when [path] is exactly what [fill] could produce. The request auditor uses it. */
    public fun matches(path: String): Boolean = matcher.matches(path)

    override fun toString(): String = text

    public companion object {
        private val slot = Regex("\\{([a-z][a-z0-9]*):([a-z]+)\\}")

        /**
         * Parses a template. Returns null when it is malformed. A template starts with `/` and
         * holds no query, fragment, backslash, space, empty segment or dot segment.
         */
        public fun parse(text: String): PathTemplate? {
            if (!text.startsWith("/")) return null
            if (text.any { it == '?' || it == '#' || it == '\\' || it.isWhitespace() }) return null
            if (text.contains("//") || text.contains("/../") || text.contains("/./")) return null
            val parts = mutableListOf<Part>()
            val names = mutableSetOf<String>()
            var cursor = 0
            for (m in slot.findAll(text)) {
                if (m.range.first > cursor) parts += Part.Literal(text.substring(cursor, m.range.first))
                val kind = PlaceholderKind.fromName(m.groupValues[2]) ?: return null
                if (!names.add(m.groupValues[1])) return null
                parts += Part.Slot(m.groupValues[1], kind)
                cursor = m.range.last + 1
            }
            if (cursor < text.length) parts += Part.Literal(text.substring(cursor))
            if (parts.any { it is Part.Literal && (it.value.contains('{') || it.value.contains('}')) }) return null
            return PathTemplate(text, parts)
        }
    }
}
