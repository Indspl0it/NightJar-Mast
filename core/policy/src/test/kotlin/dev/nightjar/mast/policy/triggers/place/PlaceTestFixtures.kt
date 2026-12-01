package dev.nightjar.mast.policy.triggers.place

import dev.nightjar.mast.core.api.model.policy.Level
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/** The test place: a park at a made-up spot, radius 250 m. Synthetic positions only. */
internal const val CENTER_LAT: Double = 10.0
internal const val CENTER_LON: Double = 20.0

/** Metres per degree of latitude on the test sphere. */
internal const val M_PER_DEG: Double = 111_194.93

internal const val SEC_NS: Long = 1_000_000_000L

internal fun place(id: String = "park", radiusM: Double = Place.DEFAULT_RADIUS_M, enabled: Boolean = true) =
    Place(id, CENTER_LAT, CENTER_LON, radiusM, PlaceTarget.ToLevel(Level.LOCKDOWN), enabled)

/** A fix [northM] metres north of the test centre at [atS] seconds. */
internal fun fixAt(northM: Double, atS: Long, accuracyM: Double? = 10.0, mock: Boolean = false) = PlaceFix(
    lat = CENTER_LAT + northM / M_PER_DEG,
    lon = CENTER_LON,
    accuracyM = accuracyM,
    elapsedNs = atS * SEC_NS,
    wallMs = 1_800_000_000_000L + atS * 1_000,
    provider = "gps",
    mock = mock,
)

/**
 * The system proximity alerts, in memory. A test sends an enter or an exit with [send]. It counts
 * the registrations, so a test can prove that nothing is registered without a place.
 */
internal class FakeProximity : PlaceProximitySource {
    private val events = MutableSharedFlow<PlaceTransition>(extraBufferCapacity = 16)

    /** The place IDs of each registration, in order. */
    val registrations = mutableListOf<List<String>>()

    /** The number of registrations that are active now. */
    var active: Int = 0
        private set

    /** When true, a registration fails as the system does when the permission is missing. */
    var refuse: Boolean = false

    fun send(placeId: String, entering: Boolean) {
        events.tryEmit(PlaceTransition(placeId, entering))
    }

    override fun transitions(places: List<Place>): Flow<PlaceTransition> = flow {
        if (refuse) throw SecurityException("no permission")
        registrations += places.map { it.id }
        active++
        try {
            emitAll(events)
        } finally {
            active--
        }
    }
}
