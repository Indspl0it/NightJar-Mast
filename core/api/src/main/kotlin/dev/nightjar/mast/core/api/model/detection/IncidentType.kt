package dev.nightjar.mast.core.api.model.detection

/**
 * The kind of event that an incident reports. Each finding names the incident type it belongs to.
 *
 * Storage (the incident kind column) uses [key], never the entry order or the entry name.
 *
 * Retired keys: a removed entry keeps its key out of use, so that an old stored row never takes
 * another meaning. [fromKey] returns null for a retired key. Never give a new entry one of these
 * keys:
 * - `call_untrusted_tower`: a call on a tower without trust. Its detector was removed.
 * - `unusual_paging`: unusual paging. Its detector was removed; the store turned its rows into
 *   `info` rows.
 *
 * @since apiLevel 1
 */
public enum class IncidentType(public val key: String) {
    /** The phone was moved to 2G. */
    FORCED_2G("forced_2g"),

    /** The network turned off ciphering or integrity protection. */
    ENCRYPTION_OFF("encryption_off"),

    /** The network asked for the permanent SIM identity. */
    SIM_ID_REQUESTED("sim_id_asked"),

    /** The phone camped on a tower that it has no reason to trust. */
    UNTRUSTED_TOWER("untrusted_tower"),

    /** The network rejected the phone and kept it off the network. */
    LOCKED_OUT("locked_out"),

    /** The network or another requestor asked for the phone location. */
    LOCATION_REQUESTED("location_asked"),

    /** The SIM card received a command from the network. */
    SIM_COMMAND("sim_command"),

    /** Call forwarding settings changed. */
    FORWARDING_CHANGED("forwarding_changed"),

    /** The modem restarted or crashed. */
    MODEM_CRASHED("modem_crashed"),

    /** The phone lost service. */
    SERVICE_DROPPED("service_dropped"),

    /** The integrity of the device or of NightJar changed. */
    DEVICE_INTEGRITY("device_integrity"),

    /** Information only. No attack is reported. */
    INFO_ONLY("info"),
    ;

    public companion object {
        /** Returns the incident type with this stored [key], or null when no type has it. */
        public fun fromKey(key: String): IncidentType? = entries.firstOrNull { it.key == key }
    }
}
