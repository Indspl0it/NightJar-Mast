package dev.nightjar.mast.detection.dsl

import nightjar.contract.v1.SecurityState

/**
 * The type of a value in a guard expression. The type checker gives a type to every node before
 * the runtime evaluates the expression.
 */
sealed interface GuardType {
    /** `true` or `false`. */
    data object Bool : GuardType

    /** A number. Counts, ratios and tail probabilities are numbers. */
    data object Number : GuardType

    /** A text. */
    data object Text : GuardType

    /** A duration, for example `10m`. */
    data object Span : GuardType

    /**
     * A tower (serving or neighbour cell). A tower field is allowed only as the argument of
     * `homePlmn`. It cannot be compared.
     */
    data object Tower : GuardType

    /**
     * An enum with a closed set of constant names. The names are the short names that analyzer
     * descriptors use, for example `NONE` for `SECURITY_STATE_NONE`.
     *
     * @property name The enum name, for error messages. Two enum types are the same type only
     *   when their names and values are equal.
     * @property values The constant names. Never empty. It never has a blank name or the
     *   protobuf zero value (`UNKNOWN`, `UNSPECIFIED`), because an unknown value is
     *   [GuardValue.Unknown] and a guard cannot test for it.
     */
    data class Enum(val name: String, val values: Set<String>) : GuardType {
        init {
            require(name.isNotBlank()) { "An enum type needs a name." }
            require(values.isNotEmpty()) { "The enum type $name needs at least one value." }
            val unknown = values.firstOrNull { it.endsWith("_UNSPECIFIED") || shortEnumName(it, "") == null }
            require(unknown == null) {
                "The enum type $name cannot have the value \"$unknown\". An unknown value is GuardValue.Unknown."
            }
        }

        companion object {
            /**
             * Makes the enum type of a protobuf enum. Each value name loses [prefix]. The zero
             * value `<PREFIX>UNSPECIFIED` (also written `UNKNOWN`) is not a value of the type: at
             * runtime it is [GuardValue.Unknown], so a guard cannot test for it and an unknown
             * value never reads as a known one.
             *
             * @param prefix The value prefix with its trailing underscore, for example
             *   `SECURITY_STATE_`.
             */
            fun fromProto(name: String, prefix: String, protoNames: Iterable<String>): Enum =
                Enum(name, protoNames.mapNotNull { shortEnumName(it, prefix) }.toCollection(LinkedHashSet()))
        }
    }

    companion object {
        /** The type of `securityState()`, from the protobuf `SecurityState` enum. */
        val SECURITY_STATE: Enum = Enum.fromProto(
            name = "SecurityState",
            prefix = SECURITY_STATE_PREFIX,
            protoNames = SecurityState.entries.map { it.name },
        )
    }
}

/** The value prefix of the protobuf `SecurityState` enum. */
internal const val SECURITY_STATE_PREFIX: String = "SECURITY_STATE_"

/** The short name that descriptors use for the zero value of every protobuf enum. */
private const val UNKNOWN_ENUM_NAME = "UNKNOWN"

private const val UNSPECIFIED_SUFFIX = "UNSPECIFIED"

/**
 * Returns the short name of the protobuf enum value [protoName]. A name without [prefix] stays as
 * it is. A blank name and the zero value (`<PREFIX>UNSPECIFIED`, or `UNKNOWN`) give null, which
 * means "not known".
 *
 * A named "unspecified" value that is not the zero value (for example `PROTOCOL_NFW_UNSPECIFIED`,
 * a delivery that names no protocol) also gives null. Its short name ends in `_UNSPECIFIED`,
 * which an enum type cannot hold, and the value says only that the real value is not known.
 * Without this, the whole enum field drops out of the schema and every descriptor that reads it
 * fails to compile.
 */
internal fun shortEnumName(protoName: String, prefix: String): String? {
    if (protoName.isBlank()) return null
    val short = if (prefix.isNotEmpty() && protoName.startsWith(prefix) && protoName.length > prefix.length) {
        protoName.substring(prefix.length)
    } else {
        protoName
    }
    if (short == UNSPECIFIED_SUFFIX || short == UNKNOWN_ENUM_NAME) return null
    return if (short.endsWith("_$UNSPECIFIED_SUFFIX")) null else short
}
