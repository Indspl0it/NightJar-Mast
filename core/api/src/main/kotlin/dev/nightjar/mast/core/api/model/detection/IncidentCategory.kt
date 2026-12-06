package dev.nightjar.mast.core.api.model.detection

/**
 * The subject of an incident. The user sees seven categories. Each [IncidentType] belongs to exactly
 * one category, see [IncidentType.category].
 *
 * Two questions decide every row of the timeline: how serious it is (the verdict, which gives the
 * layer) and what it is about (the category).
 *
 * Storage uses [key], never the entry order or the entry name. The entry order is the order of the
 * category chips.
 *
 * @since apiLevel 2
 */
public enum class IncidentCategory(public val key: String) {
    /** Ciphering and integrity protection of calls, SMS and data. */
    ENCRYPTION("encryption"),

    /** Requests for, and exposure of, the SIM and phone identity. */
    IDENTITY("identity"),

    /** The towers that the phone camps on. */
    TOWERS("towers"),

    /** Network type, service and registration. */
    NETWORK("network"),

    /** Requests for the phone location. */
    LOCATION("location"),

    /** Commands to the SIM, call forwarding, eSIM and SIM changes. */
    SIM_AND_CALLS("sim_and_calls"),

    /** The modem and the integrity of the phone and of NightJar. */
    PHONE("phone"),
    ;

    /** The incident types of this category, in the order of [IncidentType]. */
    public val types: List<IncidentType> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        IncidentType.entries.filter { it.category == this }
    }

    public companion object {
        /** Returns the category with this stored [key], or null when no category has it. */
        public fun fromKey(key: String): IncidentCategory? = entries.firstOrNull { it.key == key }
    }
}
