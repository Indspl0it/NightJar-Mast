package dev.nightjar.mast.policy.model

/**
 * The desired value of one feature, as the preset files and the user give it.
 *
 * [wire] is the stable text form that the desired state entries hold, for example `on`,
 * `mode:strip_imsi` or `interval_hours:6`. [parse] reads it back.
 */
sealed interface FeatureValue {
    val wire: String

    data object On : FeatureValue {
        override val wire: String = "on"
    }

    data object Off : FeatureValue {
        override val wire: String = "off"
    }

    /** The app suggests the action to the user and does not apply it alone. */
    data object Suggest : FeatureValue {
        override val wire: String = "suggest"
    }

    /** The app applies the action alone when a finding of [trigger] or higher appears. */
    data class Auto(val trigger: AutoTrigger) : FeatureValue {
        override val wire: String get() = "auto:${trigger.key}"
    }

    /** A named option of the feature, for example `strip_imsi`. */
    data class Mode(val mode: String) : FeatureValue {
        init {
            require(NAME.matches(mode)) { "Not a mode name: \"$mode\"" }
        }

        override val wire: String get() = "mode:$mode"
    }

    /** A check that runs every [hours] hours. */
    data class IntervalHours(val hours: Int) : FeatureValue {
        init {
            require(hours in 1..MAX_INTERVAL_HOURS) { "The interval must be 1 to $MAX_INTERVAL_HOURS hours: $hours" }
        }

        override val wire: String get() = "interval_hours:$hours"
    }

    companion object {
        /** The longest interval: one year. */
        const val MAX_INTERVAL_HOURS: Int = 24 * 366

        /** A mode name: lower snake case, at most 64 characters. */
        val NAME: Regex = Regex("^[a-z][a-z0-9_]{0,63}$")

        /** The value of [wire], or null when it is not a valid value. It never throws. */
        fun parse(wire: String): FeatureValue? {
            when (wire) {
                On.wire -> return On
                Off.wire -> return Off
                Suggest.wire -> return Suggest
            }
            val kind = wire.substringBefore(':', missingDelimiterValue = "")
            val arg = wire.substringAfter(':', missingDelimiterValue = "")
            return when (kind) {
                "auto" -> AutoTrigger.fromKey(arg)?.let { Auto(it) }
                "mode" -> if (NAME.matches(arg)) Mode(arg) else null
                "interval_hours" -> arg.takeIf { it.length in 1..4 && it.all(Char::isDigit) }
                    ?.toInt()
                    ?.takeIf { it in 1..MAX_INTERVAL_HOURS }
                    ?.let { IntervalHours(it) }
                else -> null
            }
        }
    }
}

/** The finding level at which an automatic action starts. */
enum class AutoTrigger(val key: String) {
    LIKELY_ATTACK("likely_attack"),
    WORTH_A_LOOK("worth_a_look"),
    ;

    companion object {
        fun fromKey(key: String): AutoTrigger? = entries.firstOrNull { it.key == key }
    }
}
