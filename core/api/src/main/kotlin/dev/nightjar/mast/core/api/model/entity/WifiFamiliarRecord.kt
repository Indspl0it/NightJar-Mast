package dev.nightjar.mast.core.api.model.entity

/**
 * One Wi-Fi network that the phone used, and on how many separate days.
 *
 * The user never marks a Wi-Fi network as trusted. A network is familiar after the phone used it
 * on at least [FAMILIAR_DAYS] separate days. The record holds only hashes, never the BSSID or SSID.
 *
 * @property bssidHash The keyed hash of the access point BSSID.
 * @property ssidHash The keyed hash of the network SSID.
 * @property daysSeen The number of separate days on which the phone used the network.
 * @property firstDay The first such day, as days since the epoch.
 * @property lastDay The last such day, as days since the epoch.
 * @since apiLevel 1
 */
public data class WifiFamiliarRecord(
    public val bssidHash: String,
    public val ssidHash: String,
    public val daysSeen: Int = 0,
    public val firstDay: Long,
    public val lastDay: Long,
) {
    init {
        require(bssidHash.isNotEmpty()) { "A Wi-Fi record needs a BSSID hash." }
        require(daysSeen >= 0) { "Days seen cannot be negative: $daysSeen" }
        require(firstDay <= lastDay) { "The first day cannot be after the last day." }
    }

    /**
     * True when the phone used the network on at least [FAMILIAR_DAYS] separate days.
     *
     * @since apiLevel 1
     */
    public val familiar: Boolean
        get() = daysSeen >= FAMILIAR_DAYS

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The number of separate days after which a Wi-Fi network is familiar.
         *
         * @since apiLevel 1
         */
        public const val FAMILIAR_DAYS: Int = 3
    }
}
