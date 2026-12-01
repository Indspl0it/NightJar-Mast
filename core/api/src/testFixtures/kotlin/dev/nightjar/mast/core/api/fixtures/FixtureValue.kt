package dev.nightjar.mast.core.api.fixtures

/**
 * A value of a fixture file: the tree that the JSON lines and the YAML files parse to.
 *
 * Numbers keep their text, so a 64-bit integer never loses digits.
 */
public sealed interface FixtureValue {
    /** The null value. */
    public data object Null : FixtureValue

    /** True or false. */
    public data class Bool(public val value: Boolean) : FixtureValue

    /** A number, as its text, for example `42`, `-1` or `2.5`. */
    public data class Num(public val text: String) : FixtureValue {
        /** The value as a 64-bit integer, or null when it is not an integer in range. */
        public fun asLong(): Long? = text.toLongOrNull()

        /** The value as a double, or null when the text is not a number. */
        public fun asDouble(): Double? = text.toDoubleOrNull()
    }

    /** A text value. */
    public data class Str(public val value: String) : FixtureValue

    /** A list of values. */
    public data class Arr(public val items: List<FixtureValue>) : FixtureValue

    /** An object. The keys keep their order. */
    public data class Obj(public val fields: Map<String, FixtureValue>) : FixtureValue
}

/**
 * A fixture file is not valid.
 *
 * @property file The file name, or null when the text did not come from a file.
 * @property line The 1-based line number of the problem, or 0 when it applies to the whole file.
 * @property problem What is wrong.
 */
public class FixtureFormatException(
    public val file: String?,
    public val line: Int,
    public val problem: String,
    cause: Throwable? = null,
) : Exception(buildMessage(file, line, problem), cause) {
    private companion object {
        fun buildMessage(file: String?, line: Int, problem: String): String {
            val where = file ?: "fixture"
            return if (line > 0) "$where:$line: $problem" else "$where: $problem"
        }
    }
}

/** A problem inside one value, before the reader knows the file and line. */
internal class ValueProblem(message: String) : Exception(message)
