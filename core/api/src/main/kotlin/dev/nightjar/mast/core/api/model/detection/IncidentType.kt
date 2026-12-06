package dev.nightjar.mast.core.api.model.detection

/**
 * The kind of event that an incident reports. Each finding names the incident type it belongs to.
 * Every type belongs to one [IncidentCategory].
 *
 * The type does not say how serious a row is. The verdict says that. A row with the verdict Info
 * still names its real type, so it sorts under its category.
 *
 * Storage (the incident kind column) uses [key], never the entry order or the entry name.
 *
 * Retired keys: a removed entry keeps its key out of use, so that an old stored row never takes
 * another meaning. [fromKey] returns null for a retired key. Never give a new entry one of these
 * keys:
 * - `call_untrusted_tower`: a call on a tower without trust. Its detector was removed.
 * - `unusual_paging`: unusual paging. Its detector was removed; the store turned its rows into
 *   `info` rows, and the store later gave those rows a real type.
 * - `info`: the removed Information-only type. The store gave each of its rows the real type of
 *   its findings.
 *
 * @since apiLevel 1
 */
public enum class IncidentType(public val key: String, public val category: IncidentCategory) {
    /** The phone was moved to 2G. */
    FORCED_2G("forced_2g", IncidentCategory.NETWORK),

    /** The phone moved to an older network type that is not 2G, for example 3G. */
    NETWORK_DOWNGRADED("network_downgraded", IncidentCategory.NETWORK),

    /** The network turned off ciphering or integrity protection. */
    ENCRYPTION_OFF("encryption_off", IncidentCategory.ENCRYPTION),

    /** The network asked for the permanent SIM identity, or the SIM exposes its identity. */
    SIM_ID_REQUESTED("sim_id_asked", IncidentCategory.IDENTITY),

    /** The phone camped on a tower that it has no reason to trust. */
    UNTRUSTED_TOWER("untrusted_tower", IncidentCategory.TOWERS),

    /** The network rejected the phone and kept it off the network. */
    LOCKED_OUT("locked_out", IncidentCategory.NETWORK),

    /** The network or another requestor asked for the phone location. */
    LOCATION_REQUESTED("location_asked", IncidentCategory.LOCATION),

    /** The SIM card received a command from the network, or the SIM or eSIM changed. */
    SIM_COMMAND("sim_command", IncidentCategory.SIM_AND_CALLS),

    /** Call forwarding settings changed. */
    FORWARDING_CHANGED("forwarding_changed", IncidentCategory.SIM_AND_CALLS),

    /** The modem restarted or crashed. */
    MODEM_CRASHED("modem_crashed", IncidentCategory.PHONE),

    /** The phone lost service. */
    SERVICE_DROPPED("service_dropped", IncidentCategory.NETWORK),

    /** The integrity of the device or of NightJar changed. */
    DEVICE_INTEGRITY("device_integrity", IncidentCategory.PHONE),
    ;

    public companion object {
        /** Returns the incident type with this stored [key], or null when no type has it. */
        public fun fromKey(key: String): IncidentType? = entries.firstOrNull { it.key == key }

        /** The key that the removed Information-only type used. [fromKey] returns null for it. */
        public const val RETIRED_INFO_KEY: String = "info"
    }
}
