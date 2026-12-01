package dev.nightjar.mast.backend.iradio3.policy

import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * One phone preference of the radio interface 3.0 that the radio-policy controls change.
 *
 * @property getter The method on the telephony manager that reads the preference.
 * @property setter The method on the telephony manager that changes the preference. A call sends a
 *   request to the modem.
 * @property perSim True when the preference belongs to one SIM. Else it is device-wide.
 */
public enum class Hal3Preference(
    public val getter: String,
    public val setter: String,
    public val perSim: Boolean,
) {
    /** True when the phone allows a connection without encryption or without integrity protection. */
    NULL_CIPHER_AND_INTEGRITY(
        getter = "isNullCipherAndIntegrityPreferenceEnabled",
        setter = "setNullCipherAndIntegrityEnabled",
        perSim = false,
    ),

    /** True when the modem reports cellular identifier disclosures. */
    IDENTIFIER_DISCLOSURE(
        getter = "isCellularIdentifierDisclosureNotificationsEnabled",
        setter = "setEnableCellularIdentifierDisclosureNotifications",
        perSim = false,
    ),

    /** True when the modem reports security algorithm updates (null cipher notifications). */
    SECURITY_ALGORITHM_REPORTS(
        getter = "isNullCipherNotificationsEnabled",
        setter = "setNullCipherNotificationsEnabled",
        perSim = false,
    ),

    /** True when 5G standalone (N1) registration is on for the SIM. */
    N1_MODE(
        getter = "isN1ModeEnabled",
        setter = "setN1ModeEnabled",
        perSim = true,
    ),
}

/**
 * Reads and changes the radio interface 3.0 phone preferences. The app implementation calls the
 * telephony manager by reflection.
 *
 * Every call can block, so call it on a background dispatcher. A call throws what the framework
 * throws, for example [UnsupportedOperationException] when the modem refused the feature at boot,
 * [SecurityException] without the privileged phone permission, or [NoSuchMethodException] when
 * the method does not exist on this Android version.
 */
public interface Hal3PolicySurface {
    /**
     * Reads [preference]. For a device-wide preference, [sim] is ignored. For a per-SIM preference,
     * [SimSlot.DEVICE] means the default data SIM.
     */
    public fun read(preference: Hal3Preference, sim: SimSlot): Boolean

    /** Changes [preference] to [enabled]. The same [sim] rule as [read] applies. */
    public fun write(preference: Hal3Preference, sim: SimSlot, enabled: Boolean)
}
