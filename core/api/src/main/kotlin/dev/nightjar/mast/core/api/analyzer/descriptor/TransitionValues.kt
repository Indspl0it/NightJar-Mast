package dev.nightjar.mast.core.api.analyzer.descriptor

import dev.nightjar.mast.core.api.model.detection.RawSeverity
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.toDuration

/**
 * The wait of a transition in its `from` state. The YAML value is `N events` (`1 event` for one)
 * or a duration such as `30s` or `5m`.
 *
 * @since apiLevel 1
 */
@Serializable(with = AfterSerializer::class)
public sealed interface After {
    /**
     * The YAML text of the value.
     *
     * @since apiLevel 1
     */
    public val text: String

    /**
     * A number of consumed events.
     *
     * @property count The number of events, from 1 to [MAX_EVENTS].
     * @since apiLevel 1
     */
    public data class Events(public val count: Int) : After {
        init {
            require(count in 1..MAX_EVENTS) { "The event count must be from 1 to $MAX_EVENTS." }
        }

        override val text: String
            get() = if (count == 1) "1 event" else "$count events"
    }

    /**
     * A time.
     *
     * @property duration The time. It is more than zero and at most [GuardExpr.MAX_DURATION].
     * @property text The duration as written, for example `30s`.
     * @since apiLevel 1
     */
    public data class Elapsed(public val duration: Duration, override val text: String) : After {
        init {
            require(duration > Duration.ZERO && duration <= GuardExpr.MAX_DURATION) {
                "The duration must be more than zero and at most ${GuardExpr.MAX_DURATION}."
            }
        }
    }

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The largest event count.
         *
         * @since apiLevel 1
         */
        public const val MAX_EVENTS: Int = 10_000

        private val EVENTS = Regex("^([0-9]{1,6}) events?$")
        private val DURATION = Regex("^([0-9]{1,12})(ms|s|m|h|d)$")
        private val UNITS = mapOf(
            "ms" to DurationUnit.MILLISECONDS,
            "s" to DurationUnit.SECONDS,
            "m" to DurationUnit.MINUTES,
            "h" to DurationUnit.HOURS,
            "d" to DurationUnit.DAYS,
        )

        /**
         * Returns the value for [text], or null when [text] is not `N events` with N from 1 to
         * [MAX_EVENTS], or a whole-number duration more than zero and at most
         * [GuardExpr.MAX_DURATION].
         *
         * @since apiLevel 1
         */
        public fun parseOrNull(text: String): After? {
            EVENTS.matchEntire(text)?.let { match ->
                val count = match.groupValues[1].toIntOrNull() ?: return null
                return if (count in 1..MAX_EVENTS) Events(count) else null
            }
            val match = DURATION.matchEntire(text) ?: return null
            val unit = UNITS[match.groupValues[2]] ?: return null
            val amount = match.groupValues[1].toLongOrNull() ?: return null
            if (amount < 1 || amount > GuardExpr.MAX_DURATION.toLong(unit)) return null
            return Elapsed(amount.toDuration(unit), text)
        }
    }
}

/** Reads and writes an [After] as one YAML string. */
internal object AfterSerializer : KSerializer<After> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("dev.nightjar.mast.core.api.analyzer.descriptor.After", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: After) {
        encoder.encodeString(value.text)
    }

    override fun deserialize(decoder: Decoder): After {
        val text = decoder.decodeString()
        return After.parseOrNull(text) ?: throw SerializationException(
            "\"$text\" is not a wait. Use \"N events\" (N from 1 to ${After.MAX_EVENTS}) or a duration such as 30s.",
        )
    }
}

internal object OptionalAfterSerializer : PresentOrAbsentSerializer<After>(AfterSerializer)

/**
 * The raw severity of an emit: a fixed value, or a guard expression that picks one.
 *
 * @since apiLevel 1
 */
@Serializable(with = EmitSeveritySerializer::class)
public sealed interface EmitSeverity {
    /**
     * The YAML text of the value.
     *
     * @since apiLevel 1
     */
    public val text: String

    /**
     * Returns every severity that the value can give.
     *
     * @throws GuardExprException when the value is a [Conditional] that does not parse, or whose
     *   results are not all `HIGH`, `LOW` or `INFO`.
     * @since apiLevel 1
     */
    public fun leaves(): Set<RawSeverity>

    /**
     * A fixed severity.
     *
     * @property severity The severity.
     * @since apiLevel 1
     */
    public data class Fixed(public val severity: RawSeverity) : EmitSeverity {
        override val text: String
            get() = severity.name

        override fun leaves(): Set<RawSeverity> = setOf(severity)
    }

    /**
     * A guard expression that picks the severity, for example
     * `count(IdentityRequested, 10m) >= 3 ? HIGH : LOW`. The expression is a severity constant,
     * or a ternary whose two results are again such expressions. The leaves are the constants.
     *
     * @property text The expression.
     * @since apiLevel 1
     */
    public data class Conditional(override val text: String) : EmitSeverity {
        override fun leaves(): Set<RawSeverity> {
            val out = LinkedHashSet<RawSeverity>()
            collect(GuardExpr.parse(text).root, out)
            return out
        }

        // The parser limits the tree to depth 16, so this recursion stays shallow.
        private fun collect(node: GuardNode, out: MutableSet<RawSeverity>) {
            when (node) {
                is Ternary -> {
                    collect(node.ifTrue, out)
                    collect(node.ifFalse, out)
                }
                is EnumLiteral -> {
                    val severity = RawSeverity.entries.firstOrNull { it.name == node.name }
                        ?: throw GuardExprException(node.position, "\"${node.name}\" is not HIGH, LOW or INFO.")
                    out += severity
                }
                else -> throw GuardExprException(
                    node.position,
                    "A severity expression gives HIGH, LOW or INFO in every result of its ternaries.",
                )
            }
        }
    }

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns a [Fixed] value when [text] is exactly `HIGH`, `LOW` or `INFO`, else a
         * [Conditional] value. [leaves] checks the expression.
         *
         * @since apiLevel 1
         */
        public fun of(text: String): EmitSeverity =
            RawSeverity.entries.firstOrNull { it.name == text }?.let { Fixed(it) } ?: Conditional(text)
    }
}

/** Reads and writes an [EmitSeverity] as one YAML string. The rules check a conditional value. */
internal object EmitSeveritySerializer : KSerializer<EmitSeverity> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("dev.nightjar.mast.core.api.analyzer.descriptor.EmitSeverity", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: EmitSeverity) {
        encoder.encodeString(value.text)
    }

    override fun deserialize(decoder: Decoder): EmitSeverity = EmitSeverity.of(decoder.decodeString())
}
