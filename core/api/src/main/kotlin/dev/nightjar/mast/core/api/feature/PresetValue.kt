package dev.nightjar.mast.core.api.feature

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.time.Duration

/**
 * The value that a protection preset gives to a feature.
 *
 * In YAML a value is one string: a fixed word such as `on_where_available`, `interval:<duration>`
 * (for example `interval:15m`) or `mode:<key>` (for example `mode:strict`).
 *
 * @since apiLevel 1
 */
@Serializable(with = PresetValueSerializer::class)
public sealed interface PresetValue {
    /**
     * The YAML text of this value.
     *
     * @since apiLevel 1
     */
    public val text: String

    /** The feature is off. @since apiLevel 1 */
    public data object Off : PresetValue {
        override val text: String = "off"
    }

    /** The feature is on. @since apiLevel 1 */
    public data object On : PresetValue {
        override val text: String = "on"
    }

    /** The feature is on where the phone has the capabilities it needs. @since apiLevel 1 */
    public data object OnWhereAvailable : PresetValue {
        override val text: String = "on_where_available"
    }

    /** The feature shows on the shield screen and is off. @since apiLevel 1 */
    public data object ShieldOff : PresetValue {
        override val text: String = "shield_off"
    }

    /** The feature shows on the shield screen and is on. @since apiLevel 1 */
    public data object ShieldOn : PresetValue {
        override val text: String = "shield_on"
    }

    /** The app suggests the feature to the user. @since apiLevel 1 */
    public data object Suggest : PresetValue {
        override val text: String = "suggest"
    }

    /** The app sets the feature to on when it finds a threat. @since apiLevel 1 */
    public data object AutoOnLikelyAttack : PresetValue {
        override val text: String = "auto_on_likely_attack"
    }

    /** The app sets the feature to on when it finds an event that is suspicious. @since apiLevel 1 */
    public data object AutoOnWorthALook : PresetValue {
        override val text: String = "auto_on_worth_a_look"
    }

    /** The feature detects and reports. @since apiLevel 1 */
    public data object Detect : PresetValue {
        override val text: String = "detect"
    }

    /** The feature detects and asks the user what to do. @since apiLevel 1 */
    public data object DetectPrompt : PresetValue {
        override val text: String = "detect_prompt"
    }

    /** The feature blocks. @since apiLevel 1 */
    public data object Block : PresetValue {
        override val text: String = "block"
    }

    /**
     * The feature runs once in each [duration].
     *
     * @property duration The time between two runs. It is more than zero.
     * @since apiLevel 1
     */
    public data class Interval(public val duration: Duration) : PresetValue {
        init {
            require(duration.isPositive() && duration.isFinite()) { "An interval must be more than zero: $duration" }
        }

        override val text: String
            get() = INTERVAL_PREFIX + duration.toString()
    }

    /**
     * The feature runs in the mode that [key] names.
     *
     * @property key A lower-case mode name of letters, digits and underscores.
     * @since apiLevel 1
     */
    public data class Mode(public val key: String) : PresetValue {
        init {
            require(KEY_PATTERN.matches(key)) { "Not a mode key: \"$key\"" }
        }

        override val text: String
            get() = MODE_PREFIX + key
    }

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The prefix of an [Interval] value.
         *
         * @since apiLevel 1
         */
        public const val INTERVAL_PREFIX: String = "interval:"

        /**
         * The prefix of a [Mode] value.
         *
         * @since apiLevel 1
         */
        public const val MODE_PREFIX: String = "mode:"

        internal val KEY_PATTERN: Regex = Regex("^[a-z][a-z0-9_]*$")

        // The Kotlin default duration format without a sign, for example "15m" or "1h 30m".
        // The schema uses the same pattern. ISO-8601 text such as "PT15M" is not allowed.
        // Units come in the fixed order d, h, m, s, ms, us, ns, each at most one time, with one
        // space between parts. Only the last part can have a fraction. The text starts with a
        // digit and does not end with a space. At least one digit is not zero, so the duration is
        // more than zero.
        internal const val DURATION_NUMBER: String = "[0-9]+(?:\\.[0-9]+)?"
        internal val DURATION_PATTERN: Regex = Regex(
            "^(?=[0-9])(?=.*[1-9])(?!.* $)(?!.*\\..* )" +
                listOf("d", "h", "m", "s", "ms", "us").joinToString("") { "(?:$DURATION_NUMBER$it(?: |$))?" } +
                "(?:${DURATION_NUMBER}ns)?$",
        )

        /**
         * Every value that is one fixed word.
         *
         * @since apiLevel 1
         */
        public val fixedValues: List<PresetValue> = listOf(
            Off,
            On,
            OnWhereAvailable,
            ShieldOff,
            ShieldOn,
            Suggest,
            AutoOnLikelyAttack,
            AutoOnWorthALook,
            Detect,
            DetectPrompt,
            Block,
        )

        /**
         * Returns the value for [text], or null when [text] is not a preset value.
         *
         * @since apiLevel 1
         */
        public fun parseOrNull(text: String): PresetValue? {
            fixedValues.firstOrNull { it.text == text }?.let { return it }
            if (text.startsWith(INTERVAL_PREFIX)) {
                val durationText = text.removePrefix(INTERVAL_PREFIX)
                if (!DURATION_PATTERN.matches(durationText)) return null
                val duration = Duration.parseOrNull(durationText) ?: return null
                return if (duration.isPositive() && duration.isFinite()) Interval(duration) else null
            }
            if (text.startsWith(MODE_PREFIX)) {
                val key = text.removePrefix(MODE_PREFIX)
                return if (KEY_PATTERN.matches(key)) Mode(key) else null
            }
            return null
        }

        /**
         * Returns the value for [text]. Throws [IllegalArgumentException] when [text] is not a preset value.
         *
         * @since apiLevel 1
         */
        public fun parse(text: String): PresetValue =
            requireNotNull(parseOrNull(text)) { "Not a preset value: \"$text\"" }
    }
}

/** Reads and writes a [PresetValue] as one YAML string. */
internal object PresetValueSerializer : KSerializer<PresetValue> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("dev.nightjar.mast.core.api.feature.PresetValue", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: PresetValue) {
        encoder.encodeString(value.text)
    }

    override fun deserialize(decoder: Decoder): PresetValue {
        val text = decoder.decodeString()
        return PresetValue.parseOrNull(text) ?: throw SerializationException("Not a preset value: \"$text\"")
    }
}
