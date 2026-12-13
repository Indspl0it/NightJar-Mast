package dev.nightjar.mast.ui.protect.shield

/**
 * The parts of a group setting (a setting that sets other settings, such as coarse location) that do not
 * have their value now. The shield sheet names them when the setting is partly on. It only reads.
 */
interface ShieldPartsNotAtValue {
    /**
     * The parts of [featureId] that do not have their value now, in display order. Empty for a setting that
     * has no parts, or that is off.
     */
    suspend fun of(featureId: String): List<ShieldPartGap>

    /**
     * The stock value of the group setting [featureId] as the word "on" or "off", or null for a feature that is
     * not a group setting. A group setting is NightJar's own: its stock is known by definition, also when no
     * journal change of it is open.
     */
    fun stockKeyOf(featureId: String): String?
}

/**
 * One part of a group setting that does not have its value.
 *
 * @property featureId The feature ID of the part.
 * @property reasonKey Why the group setting could not set the part: a reason key of the policy (a string
 *   resource name), or `failed`. Null when the part is set and only waits for its own change.
 */
data class ShieldPartGap(val featureId: String, val reasonKey: String? = null)
