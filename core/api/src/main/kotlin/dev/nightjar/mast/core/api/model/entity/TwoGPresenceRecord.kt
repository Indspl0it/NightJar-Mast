package dev.nightjar.mast.core.api.model.entity

/**
 * What the phone learned about 2G for one network at one place.
 *
 * There is no operator table. The phone learns from its own history whether 2G is normal for a
 * network at a place.
 *
 * @property plmn The serving network, as MCC-MNC text (for example "001-01"). To parse it, use
 *   the detection model's `Plmn` type.
 * @property placeKey The place, as the own-history tower trust names it.
 * @property daysSeen The number of separate days on which the phone used this network's 2G cells
 *   at this place.
 * @property firstDay The first such day, as days since the epoch, or null.
 * @property lastDay The last such day, as days since the epoch, or null.
 * @property sibGeranSeen True when this network's secured LTE cells at this place broadcast 2G
 *   neighbours.
 * @property lastIncidentMs When the last incident happened at this place on this network, in UTC
 *   epoch milliseconds, or null when none happened.
 * @since apiLevel 1
 */
public data class TwoGPresenceRecord(
    public val plmn: String,
    public val placeKey: String,
    public val daysSeen: Int = 0,
    public val firstDay: Long? = null,
    public val lastDay: Long? = null,
    public val sibGeranSeen: Boolean = false,
    public val lastIncidentMs: Long? = null,
) {
    init {
        require(plmn.isNotEmpty()) { "A 2G presence record needs a network." }
        require(placeKey.isNotEmpty()) { "A 2G presence record needs a place key." }
        require(daysSeen >= 0) { "Days seen cannot be negative: $daysSeen" }
        if (firstDay != null && lastDay != null) {
            require(firstDay <= lastDay) { "The first day cannot be after the last day." }
        }
    }
}
