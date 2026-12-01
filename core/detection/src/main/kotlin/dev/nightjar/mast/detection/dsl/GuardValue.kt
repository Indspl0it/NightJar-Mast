package dev.nightjar.mast.detection.dsl

import kotlin.time.Duration

/**
 * A runtime value in a guard expression. [Unknown] stands for a value that the context could not
 * give: an absent field, a context that is not ready, or a failed lookup. Every operation on
 * [Unknown] gives [Unknown], except `false && x` (false) and `true || x` (true).
 */
sealed interface GuardValue {
    /** A boolean. */
    data class Bool(val value: Boolean) : GuardValue

    /** A number. A NaN number compares as [Unknown]. */
    data class Num(val value: Double) : GuardValue

    /** A text. */
    data class Text(val value: String) : GuardValue

    /** A duration. */
    data class Span(val value: Duration) : GuardValue

    /** An enum constant, by its short name (for example `NONE`, not `SECURITY_STATE_NONE`). */
    data class Constant(val name: String) : GuardValue

    /** The value is not known. */
    data object Unknown : GuardValue

    companion object {
        /** The boolean value for [value]. */
        fun of(value: Boolean): GuardValue = if (value) TRUE else FALSE

        /** The boolean value for [value], or [Unknown] when [value] is null. */
        fun ofNullable(value: Boolean?): GuardValue = if (value == null) Unknown else of(value)

        /** The number value for [value], or [Unknown] when [value] is null or NaN. */
        fun ofNumber(value: Double?): GuardValue = if (value == null || value.isNaN()) Unknown else Num(value)

        /**
         * The enum value for the protobuf enum value [protoName]. The value loses [prefix] (for
         * example `SECURITY_STATE_`). A null or blank [protoName] (absent field) and the zero
         * value `<PREFIX>UNSPECIFIED` give [Unknown], so `!= NONE` and `== NONE` are both
         * unknown for them.
         */
        fun ofProtoEnum(protoName: String?, prefix: String): GuardValue {
            val short = protoName?.let { shortEnumName(it, prefix) } ?: return Unknown
            return Constant(short)
        }

        private val TRUE = Bool(true)
        private val FALSE = Bool(false)
    }
}
