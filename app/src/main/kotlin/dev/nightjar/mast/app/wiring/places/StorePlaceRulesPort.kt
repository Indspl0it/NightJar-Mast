package dev.nightjar.mast.app.wiring.places

import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.policy.triggers.place.FilePlaceStore
import dev.nightjar.mast.policy.triggers.place.Place
import dev.nightjar.mast.policy.triggers.place.PlaceLocationSource
import dev.nightjar.mast.policy.triggers.place.PlacePermission
import dev.nightjar.mast.policy.triggers.place.PlaceTarget
import dev.nightjar.mast.ui.protect.rules.places.PlaceAddResult
import dev.nightjar.mast.ui.protect.rules.places.PlaceRule
import dev.nightjar.mast.ui.protect.rules.places.PlaceRulesPort
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The places rules screen over the place store of the place trigger. The trigger reads the same
 * store, so a saved, changed or deleted place applies at the next location fix.
 *
 * - "Add here" takes one satellite fix, never a network or fused fix, and refuses a fix that an app
 *   made up. The new place gets the first free ID `place-<n>` from the store.
 * - A change keeps the centre of the place. A place with a set of shield values keeps the set
 *   unless the screen gives a level.
 * - The radius is kept inside the limits of the place store.
 *
 * @param store The place store.
 * @param location The satellite location source.
 * @param permission Whether the location permission is granted.
 * @param fixTimeoutMs How long "add here" waits for a satellite fix.
 */
class StorePlaceRulesPort(
    private val store: FilePlaceStore,
    private val location: PlaceLocationSource,
    private val permission: PlacePermission,
    private val fixTimeoutMs: Long = DEFAULT_FIX_TIMEOUT_MS,
) : PlaceRulesPort {

    private val mutex = Mutex()

    override val places: Flow<List<PlaceRule>> = store.places.map { list -> list.map(::toRule) }

    override suspend fun addHere(level: Level, radiusM: Int): PlaceAddResult {
        if (!permission.granted()) return PlaceAddResult.NoPermission
        val fix = try {
            location.currentFix(fixTimeoutMs)
        } catch (_: SecurityException) {
            return PlaceAddResult.NoPermission
        }
        if (fix == null || fix.mock) return PlaceAddResult.NoLocation
        // The store picks the free ID under its own lock, so a place that the map adds at the same
        // time never takes the same ID.
        val id = store.addWithFreeId { freeId ->
            Place(
                id = freeId,
                lat = fix.lat,
                lon = fix.lon,
                radiusM = clampRadius(radiusM),
                target = PlaceTarget.ToLevel(level),
                enabled = true,
            )
        }
        return if (id != null) PlaceAddResult.Saved(id) else PlaceAddResult.Full
    }

    override suspend fun update(rule: PlaceRule): Boolean = mutex.withLock {
        val old = store.places.first().firstOrNull { it.id == rule.id } ?: return@withLock false
        val target = rule.level?.let { PlaceTarget.ToLevel(it) } ?: old.target
        // A place with a boundary keeps its radius: the radius is the circle of the same area.
        val radius = if (old.outline != null) old.radiusM else clampRadius(rule.radiusM)
        store.put(old.copy(radiusM = radius, target = target, enabled = rule.enabled))
    }

    override suspend fun remove(id: String): Boolean = mutex.withLock { store.remove(id) }

    private companion object {
        /** How long "add here" waits for a satellite fix. */
        const val DEFAULT_FIX_TIMEOUT_MS: Long = 30_000L

        fun clampRadius(radiusM: Int): Double = radiusM.toDouble().coerceIn(Place.MIN_RADIUS_M, Place.MAX_RADIUS_M)

        fun toRule(place: Place): PlaceRule = PlaceRule(
            id = place.id,
            level = (place.target as? PlaceTarget.ToLevel)?.level,
            radiusM = place.radiusM.roundToInt(),
            enabled = place.enabled,
            city = place.city,
            outlined = place.outline != null,
        )
    }
}
