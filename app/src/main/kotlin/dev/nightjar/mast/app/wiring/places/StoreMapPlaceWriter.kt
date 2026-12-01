package dev.nightjar.mast.app.wiring.places

import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.policy.triggers.place.FilePlaceStore
import dev.nightjar.mast.policy.triggers.place.Place
import dev.nightjar.mast.policy.triggers.place.PlaceTarget
import dev.nightjar.mast.ui.map.vm.MapPlaceWriter
import dev.nightjar.mast.ui.map.vm.PlaceWriteResult

/**
 * Adds a place at a point that the user chose on the map. The place goes in the same store that the
 * place trigger and the places rules screen use, so it applies at the next location fix and shows in
 * Protect.
 *
 * The store gives the place its ID (`place-<n>`, the first free one) under its own lock, so the
 * places rules screen can add a place at the same time without a clash. The name that the user typed
 * is kept as it is, in the name field of the place: the screens show that name, never the ID. A
 * blank name saves the place with no name, and the screens then show the default label.
 *
 * The radius is kept inside the limits of the place store. A write that fails throws, and the map
 * screen reports it.
 */
class StoreMapPlaceWriter(private val store: FilePlaceStore) : MapPlaceWriter {

    override suspend fun add(name: String, at: MapPosition, level: Level, radiusM: Int): PlaceWriteResult {
        val id = store.addWithFreeId { freeId ->
            Place(
                id = freeId,
                lat = at.lat,
                lon = at.lon,
                radiusM = radiusM.toDouble().coerceIn(Place.MIN_RADIUS_M, Place.MAX_RADIUS_M),
                target = PlaceTarget.ToLevel(level),
                enabled = true,
                name = Place.cleanName(name),
            )
        }
        return if (id != null) PlaceWriteResult.Saved(id) else PlaceWriteResult.Full
    }
}
