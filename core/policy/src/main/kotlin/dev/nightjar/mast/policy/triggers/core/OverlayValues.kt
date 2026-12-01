package dev.nightjar.mast.policy.triggers.core

import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.policy.model.AutoTrigger
import dev.nightjar.mast.policy.model.FeatureValue
import kotlin.time.Duration.Companion.hours

/**
 * Turns the preset values of a trigger overlay into the feature values of the merge, and orders
 * two values of one feature by strictness.
 */
object OverlayValues {

    /**
     * The feature value for [value], or null when the merge has no matching value. A null result
     * means the overlay leaves that feature alone; it never turns into a weaker value.
     *
     * - off and shield off are off; on, on where available, shield on and block are on;
     * - suggest is suggest; the two automatic values keep their finding level;
     * - detect and detect with a prompt become the modes `detect` and `detect_prompt`;
     * - an interval of whole hours becomes an hour interval; any other interval has no match;
     * - a mode keeps its name when the merge accepts the name.
     */
    fun featureValue(value: PresetValue): FeatureValue? = when (value) {
        PresetValue.Off, PresetValue.ShieldOff -> FeatureValue.Off
        PresetValue.On, PresetValue.OnWhereAvailable, PresetValue.ShieldOn, PresetValue.Block -> FeatureValue.On
        PresetValue.Suggest -> FeatureValue.Suggest
        PresetValue.AutoOnLikelyAttack -> FeatureValue.Auto(AutoTrigger.LIKELY_ATTACK)
        PresetValue.AutoOnWorthALook -> FeatureValue.Auto(AutoTrigger.WORTH_A_LOOK)
        PresetValue.Detect -> FeatureValue.Mode(DETECT_MODE)
        PresetValue.DetectPrompt -> FeatureValue.Mode(DETECT_PROMPT_MODE)
        is PresetValue.Interval -> {
            val whole = value.duration.inWholeHours
            val exact = whole >= 1 && value.duration == whole.hours
            if (exact && whole <= FeatureValue.MAX_INTERVAL_HOURS) FeatureValue.IntervalHours(whole.toInt()) else null
        }
        is PresetValue.Mode -> if (FeatureValue.NAME.matches(value.key)) FeatureValue.Mode(value.key) else null
    }

    /**
     * Compares the strictness of [a] and [b]: more than zero when [a] protects more, less than zero
     * when [b] protects more, zero when they are the same, and null when the two values cannot be
     * compared (for example two different modes).
     *
     * Order of the switch values: off, suggest, automatic on a threat, automatic on an event
     * that is suspicious, on. A shorter check interval is stricter than a longer one.
     */
    fun compareStrictness(a: FeatureValue, b: FeatureValue): Int? {
        if (a == b) return 0
        val rankA = switchRank(a)
        val rankB = switchRank(b)
        if (rankA != null && rankB != null) return rankA.compareTo(rankB)
        if (a is FeatureValue.IntervalHours && b is FeatureValue.IntervalHours) return b.hours.compareTo(a.hours)
        return null
    }

    private fun switchRank(value: FeatureValue): Int? = when (value) {
        FeatureValue.Off -> 0
        FeatureValue.Suggest -> 1
        is FeatureValue.Auto -> when (value.trigger) {
            AutoTrigger.LIKELY_ATTACK -> 2
            AutoTrigger.WORTH_A_LOOK -> 3
        }
        FeatureValue.On -> 4
        is FeatureValue.Mode, is FeatureValue.IntervalHours -> null
    }

    /** The mode of a feature that detects and reports. */
    const val DETECT_MODE: String = "detect"

    /** The mode of a feature that detects and asks the user what to do. */
    const val DETECT_PROMPT_MODE: String = "detect_prompt"
}
