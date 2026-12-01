package dev.nightjar.mast.ui.protect.home.vm

/**
 * The six shields that the Protect screen shows, in the order of the level model.
 *
 * The screen uses this list only when no feature descriptor source is bound yet. Each entry names
 * a feature and its icon; the title and the one-line meaning are strings in the UI module. A shield
 * from this list is never shown as on: its state is "not available yet" until a protection state
 * source reports it.
 *
 * @property featureId The ID of the feature descriptor.
 * @property icon The Material Symbols name.
 */
enum class ShieldKey(val featureId: String, val icon: String) {
    BLOCK_2G("block_2g", "signal_cellular_off"),
    REQUIRE_ENCRYPTION("require_encryption", "lock"),
    HIDE_SIM_ID("hide_sim_id", "badge"),
    SILENT_SMS_ALERTS("silent_sms_alerts", "sms"),
    CALL_FORWARDING_WATCH("call_forwarding_watchdog", "phone_forwarded"),
    LOCK_DOWN_ON_ATTACK("lockdown_on_attack", "bolt"),
    ;

    companion object {
        /** The entry for [featureId], or null. */
        fun of(featureId: String): ShieldKey? = entries.firstOrNull { it.featureId == featureId }
    }
}

/** The number of shields that the Protect screen shows. More shields are on the Rules screen. */
const val PROTECT_SHIELD_COUNT: Int = 6
