package dev.nightjar.mast.core.api.ui

/**
 * The fixed places on host screens where a [UiContribution] can be shown.
 *
 * The slot IDs are frozen. A new slot is a contract change. An existing ID never changes.
 *
 * @property id The stable text ID of the slot.
 * @since apiLevel 1
 */
public enum class UiContributionSlot(public val id: String) {
    /**
     * On the status screen, below the list of checks.
     *
     * @since apiLevel 1
     */
    STATUS_BELOW_CHECKS("status.below_checks"),

    /**
     * On the health screen, below the SIM section.
     *
     * @since apiLevel 1
     */
    HEALTH_BELOW_SIM("health.below_sim"),

    /**
     * On the protect screen, below the list of rules.
     *
     * @since apiLevel 1
     */
    PROTECT_BELOW_RULES("protect.below_rules"),
    ;

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns the slot with the text ID [id], or null when no slot has that ID.
         *
         * @since apiLevel 1
         */
        public fun fromId(id: String): UiContributionSlot? = entries.firstOrNull { it.id == id }
    }
}
