package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.policy.Level
import kotlinx.coroutines.flow.Flow

/**
 * Reads the places that the user marked, for the Map tab and the Places rules.
 *
 * This interface only reads. Each function emits the current value first, then a new value each
 * time the places change.
 *
 * @since apiLevel 1
 */
public interface PlaceReader {

    /**
     * Emits all places, in name order, at most [ReadLimits.MAX_ITEMS] of them.
     *
     * @since apiLevel 1
     */
    public fun places(): Flow<List<PlaceSummary>>

    /**
     * Emits the place that holds the point, or null when no place holds it. When more than one place
     * holds the point, the one with the smallest radius wins. The Map long-press uses this to
     * decide between "Add place here" and "Edit place".
     *
     * @throws IllegalArgumentException when [lat] or [lon] is out of range or not finite.
     * @since apiLevel 1
     */
    public fun placeAt(lat: Double, lon: Double): Flow<PlaceSummary?>
}

/**
 * One place that the user marked.
 *
 * @property placeId The ID of the place.
 * @property name The name that the user gave.
 * @property lat The latitude of the centre, from -90 to 90.
 * @property lon The longitude of the centre, from -180 to 180.
 * @property radiusM The radius in metres. It is more than 0.
 * @property level The protection level for the place, or null when the place follows the level of the phone.
 * @property outline The corners of the boundary when the place is a city boundary and not a circle, or
 *   empty for a circle. The centre and the radius are then those of the circle with the same area.
 * @since apiLevel 1
 */
public data class PlaceSummary(
    public val placeId: String,
    public val name: String,
    public val lat: Double,
    public val lon: Double,
    public val radiusM: Int,
    public val level: Level? = null,
    public val outline: List<MapPosition> = emptyList(),
) {
    init {
        require(placeId.isNotBlank()) { "A place needs an ID." }
        require(name.isNotBlank()) { "A place needs a name." }
        require(lat.isFinite() && lat in -90.0..90.0) { "A latitude is from -90 to 90: $lat" }
        require(lon.isFinite() && lon in -180.0..180.0) { "A longitude is from -180 to 180: $lon" }
        require(radiusM > 0) { "A radius is more than 0 metres: $radiusM" }
    }
}
