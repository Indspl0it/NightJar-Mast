package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.PlaceReader
import dev.nightjar.mast.core.api.read.PlaceSummary
import dev.nightjar.mast.core.api.read.ReadLimits
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * An in-memory [PlaceReader].
 *
 * Places come in name order, then ID order. [placeAt] returns the place with the smallest radius
 * that holds the point, and the lowest ID when two have the same radius. A place holds a point when
 * the great-circle distance from its centre is [PlaceSummary.radiusM] or less. A bad point throws at
 * the call, before a flow exists.
 */
public class FakePlaceReader(
    places: List<PlaceSummary> = emptyList(),
) : PlaceReader {
    private val state = MutableStateFlow(toMap(places))

    override fun places(): Flow<List<PlaceSummary>> =
        state.map { map ->
            map.values.sortedWith(compareBy({ it.name.lowercase() }, { it.placeId })).take(ReadLimits.MAX_ITEMS)
        }.distinctUntilChanged()

    override fun placeAt(lat: Double, lon: Double): Flow<PlaceSummary?> {
        require(lat.isFinite() && lat in -90.0..90.0) { "A latitude is from -90 to 90: $lat" }
        require(lon.isFinite() && lon in -180.0..180.0) { "A longitude is from -180 to 180: $lon" }
        return state.map { map ->
            map.values
                .filter { distanceM(lat, lon, it.lat, it.lon) <= it.radiusM }
                .minWithOrNull(compareBy({ it.radiusM }, { it.placeId }))
        }.distinctUntilChanged()
    }

    /** Adds [place], or replaces the stored place with the same ID. */
    public fun upsert(place: PlaceSummary) {
        state.update { it + (place.placeId to place) }
    }

    /** Removes the place with [placeId]. Removing an unknown place changes nothing. */
    public fun remove(placeId: String) {
        state.update { it - placeId }
    }

    public companion object {
        private const val EARTH_RADIUS_M: Double = 6_371_000.0

        /** A reader seeded with the home place and the office place of the seeded map. */
        public fun seeded(): FakePlaceReader = FakePlaceReader(ReadModelSeed.places())

        private fun toMap(places: List<PlaceSummary>): Map<String, PlaceSummary> {
            val map = places.associateBy { it.placeId }
            require(map.size == places.size) { "Each place ID appears once." }
            return map
        }

        private fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
            return 2 * EARTH_RADIUS_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
        }
    }
}
