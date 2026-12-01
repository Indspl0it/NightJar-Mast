package dev.nightjar.mast.core.api.model.entity

import nightjar.contract.v1.NetType

/**
 * One tower that this phone learned from its own history.
 *
 * External tower data is not used. Every record comes from the phone's own sightings.
 *
 * @property id The database ID of the tower, or 0 before the store assigns one.
 * @property radio The network type of the tower.
 * @property mcc The mobile country code.
 * @property mnc The mobile network code.
 * @property area The tracking area code or location area code.
 * @property cid The cell ID.
 * @property lat The estimated latitude, or null when not known.
 * @property lon The estimated longitude, or null when not known.
 * @property rangeM The estimated range in metres, or null when not known.
 * @property samples The number of position fixes in the estimate, or null when not known.
 * @property firstSeenMs When the phone first saw the tower, in UTC epoch milliseconds, or null.
 * @property lastSeenMs When the phone last saw the tower, in UTC epoch milliseconds, or null.
 * @property trust The trust state of the tower, as the trust engine names it, or null.
 * @since apiLevel 1
 */
public data class TowerRecord(
    public val id: Long = 0,
    public val radio: NetType,
    public val mcc: Int,
    public val mnc: Int,
    public val area: Long,
    public val cid: Long,
    public val lat: Double? = null,
    public val lon: Double? = null,
    public val rangeM: Int? = null,
    public val samples: Int? = null,
    public val firstSeenMs: Long? = null,
    public val lastSeenMs: Long? = null,
    public val trust: String? = null,
) {
    init {
        require(mcc in MCC_RANGE) { "A mobile country code has 3 digits: $mcc" }
        require(mnc in MNC_RANGE) { "A mobile network code has 2 or 3 digits: $mnc" }
        require(area >= 0) { "An area code cannot be negative: $area" }
        require(cid >= 0) { "A cell ID cannot be negative: $cid" }
        require((lat == null) == (lon == null)) { "A position needs both latitude and longitude." }
    }

    private companion object {
        val MCC_RANGE: IntRange = 0..999
        val MNC_RANGE: IntRange = 0..999
    }
}
