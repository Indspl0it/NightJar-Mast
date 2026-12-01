package dev.nightjar.mast.core.api.ui

/**
 * The fixed places on host screens where a [StateSlotProvider] can be shown.
 *
 * The keys are frozen. A new key is a contract change. An existing ID never changes.
 *
 * @property id The stable text ID of the key.
 * @since apiLevel 1
 */
public enum class StateSlotKey(public val id: String) {
    /**
     * The banner at the top of the status screen.
     *
     * @since apiLevel 1
     */
    STATUS_BANNER("status.banner"),

    /**
     * The main content of the status screen, for states that replace the verdict.
     *
     * @since apiLevel 1
     */
    STATUS_CONTENT("status.content"),

    /**
     * The banner at the top of the health screen.
     *
     * @since apiLevel 1
     */
    HEALTH_BANNER("health.banner"),

    /**
     * The banner at the top of the protect screen.
     *
     * @since apiLevel 1
     */
    PROTECT_BANNER("protect.banner"),

    /**
     * The content of the timeline screen when it has no incidents.
     *
     * @since apiLevel 1
     */
    TIMELINE_EMPTY("timeline.empty"),

    /**
     * The content of the map screen when it has no towers.
     *
     * @since apiLevel 1
     */
    MAP_EMPTY("map.empty"),

    /**
     * The SIM section of the radio screen.
     *
     * @since apiLevel 1
     */
    RADIO_SIMS("radio.sims"),

    /**
     * The SIM picker in the lockdown sheet.
     *
     * @since apiLevel 1
     */
    LOCKDOWN_SIM_PICKER("lockdown.simpicker"),

    /**
     * The banner above the modem rules on the rules screen.
     *
     * @since apiLevel 1
     */
    RULES_MODEM_BANNER("rules.modem.banner"),
    ;

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns the key with the text ID [id], or null when no key has that ID.
         *
         * @since apiLevel 1
         */
        public fun fromId(id: String): StateSlotKey? = entries.firstOrNull { it.id == id }
    }
}
