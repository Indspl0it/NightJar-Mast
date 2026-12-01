package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.PlaceReader
import dev.nightjar.mast.core.api.read.PlaceSummary
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.policy.triggers.place.Place
import dev.nightjar.mast.policy.triggers.place.PlaceSource
import dev.nightjar.mast.policy.triggers.place.PlaceTarget
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The places that the user marked, over the place store that the place rules and the place trigger
 * read. [nameOf] gives the name that the screens show: the name that the user typed, or a default
 * label for a place with no name. The screens never show a store ID.
 * A change of the store emits a new value at once.
 *
 * The level of a place is the level that the place applies, or null when the place applies a set of
 * feature values and not a level.
 */
internal class StorePlaceReader(
    private val source: PlaceSource,
    private val nameOf: (Place) -> String,
) : PlaceReader {

    override fun places(): Flow<List<PlaceSummary>> = source.places
        .map { list ->
            list.map(::summaryOf)
                .sortedWith(NAME_ORDER)
                .take(ReadLimits.MAX_ITEMS)
        }
        .distinctUntilChanged()

    override fun placeAt(lat: Double, lon: Double): Flow<PlaceSummary?> {
        require(lat.isFinite() && lat in -90.0..90.0) { "A latitude is from -90 to 90: $lat" }
        require(lon.isFinite() && lon in -180.0..180.0) { "A longitude is from -180 to 180: $lon" }
        return source.places
            .map { list ->
                list.filter { it.contains(lat, lon) }
                    .minWithOrNull(compareBy<Place>({ it.radiusM }, { it.id }))
                    ?.let(::summaryOf)
            }
            .distinctUntilChanged()
    }

    private fun summaryOf(place: Place): PlaceSummary = PlaceSummary(
        placeId = place.id,
        name = nameOf(place),
        lat = place.lat,
        lon = place.lon,
        radiusM = place.radiusM.roundToInt().coerceAtLeast(1),
        level = (place.target as? PlaceTarget.ToLevel)?.level,
        outline = place.outline.orEmpty().map { MapPosition(it.lat, it.lon) },
    )

    internal companion object {
        /** The number at the end of an ID such as `place-12`, or null. */
        fun numberOf(placeId: String): Int? = TRAILING_NUMBER.find(placeId)?.groupValues?.get(1)?.toIntOrNull()

        /** Name order that puts "Place 2" before "Place 10". */
        val NAME_ORDER: Comparator<PlaceSummary> = Comparator { a, b -> compareNames(a.name, b.name, a.placeId, b.placeId) }

        private val TRAILING_NUMBER = Regex("""(\d+)$""")

        private fun compareNames(a: String, b: String, idA: String, idB: String): Int {
            val partsA = split(a)
            val partsB = split(b)
            val byPrefix = partsA.first.compareTo(partsB.first, ignoreCase = true)
            if (byPrefix != 0) return byPrefix
            val numberA = partsA.second
            val numberB = partsB.second
            if (numberA != null && numberB != null && numberA != numberB) return numberA.compareTo(numberB)
            val byText = a.compareTo(b, ignoreCase = true)
            return if (byText != 0) byText else idA.compareTo(idB)
        }

        private fun split(name: String): Pair<String, Long?> {
            val match = TRAILING_NUMBER.find(name.trim()) ?: return name.trim() to null
            val number = match.groupValues[1].toLongOrNull() ?: return name.trim() to null
            return name.trim().substring(0, match.range.first) to number
        }
    }
}
