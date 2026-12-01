package dev.nightjar.mast.enforcement.runtime

/**
 * The mechanisms that change what a radio does on a phone with two SIMs. A change of one SIM with
 * one of them can disturb the other SIM too, because the modem arbitrates the shared radio. The
 * runtime publishes the step events of such a change also as device-wide events. The service lost
 * notice uses them: when a SIM loses service after one of them, the user can put these changes back.
 */
object RadioMechanisms {
    /** The mechanism names, as the plans of the actions give them. */
    val ALL: Set<String> = setOf(
        "radio_power_cycle",
        "modem_restart",
        "airplane_mode",
        "user_reason_mask",
        "enable_2g_reason",
        "cell_avoid",
        "hal_n1_mode",
        "root_binder_toggle",
        "qmi_nas_mode_pref",
    )
}
