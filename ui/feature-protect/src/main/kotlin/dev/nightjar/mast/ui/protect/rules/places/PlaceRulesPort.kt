package dev.nightjar.mast.ui.protect.rules.places

import dev.nightjar.mast.core.api.model.policy.Level
import kotlinx.coroutines.flow.Flow

/**
 * One saved place as the places rules screen shows it. The centre of the place never leaves the
 * place store, so the screen never shows or sends it.
 *
 * @property id The place ID.
 * @property level The level that applies inside the place, or null when the place applies a set
 *   of shield values instead of a level.
 * @property radiusM The radius in metres.
 * @property enabled False while the user turned the place off.
 * @property city True for a place that city search added.
 * @property outlined True when the place has a boundary and not a circle. Its radius is then fixed.
 */
data class PlaceRule(
    val id: String,
    val level: Level?,
    val radiusM: Int,
    val enabled: Boolean,
    val city: Boolean = false,
    val outlined: Boolean = false,
)

/** The result of [PlaceRulesPort.addHere]. */
sealed interface PlaceAddResult {
    /** The place is saved with [id]. */
    data class Saved(val id: String) : PlaceAddResult

    /** The location permission is missing. Nothing is saved. */
    data object NoPermission : PlaceAddResult

    /** No satellite fix came in time, or the fix came from an app that makes up locations. */
    data object NoLocation : PlaceAddResult

    /** The list of places is full. Nothing is saved. */
    data object Full : PlaceAddResult

    /** The map data no longer has the boundary of the city. Nothing is saved. */
    data object NoBoundary : PlaceAddResult
}

/**
 * The saved places of the place trigger. The app binds it to the place store; the place trigger
 * reads the same store, so a change applies at the next location fix. Places stay on the phone.
 */
interface PlaceRulesPort {
    /** The saved places, in their stored order: the current list, then each change. */
    val places: Flow<List<PlaceRule>>

    /**
     * Saves the current location as a new place with [level] and [radiusM]. The radius is kept
     * inside the limits of the place store.
     *
     * @throws java.io.IOException when the place cannot be stored.
     */
    suspend fun addHere(level: Level, radiusM: Int): PlaceAddResult

    /**
     * Changes the place with the ID of [rule]: its radius, its switch and, when [PlaceRule.level]
     * is not null, its level. Returns false when no place has that ID.
     *
     * @throws java.io.IOException when the change cannot be stored.
     */
    suspend fun update(rule: PlaceRule): Boolean

    /**
     * Deletes the place with [id]. Returns false when no place has that ID.
     *
     * @throws java.io.IOException when the change cannot be stored.
     */
    suspend fun remove(id: String): Boolean
}
