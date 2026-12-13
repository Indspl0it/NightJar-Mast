package dev.nightjar.mast.ui.protect.rules.modem

/** The value of a modem rule that is on the phone now. */
enum class ModemRuleValue {
    /** The setting has its "on" value. */
    ON,

    /** The setting has its "off" (stock) value. */
    OFF,

    /** The setting has a value that is neither the "on" nor the "off" value. */
    CUSTOM,

    /**
     * The setting is on, but a part of it does not have its value yet (for example a member of a group
     * setting that is not available or not applied). Turning it on again changes nothing more.
     */
    PARTIAL,

    /** The value cannot be read now. */
    UNKNOWN,
}

/**
 * Reads the current value of each modem rule on the phone. It only reads: it changes nothing. The
 * app binds it to the actions of each feature.
 */
fun interface ModemRuleValues {
    /**
     * The current value of [featureId]. [perSim] is true for a feature that has a value per SIM; the
     * value of the first SIM slot is read then.
     */
    suspend fun current(featureId: String, perSim: Boolean): ModemRuleValue
}
