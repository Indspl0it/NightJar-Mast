package dev.nightjar.mast.ui.map.vm

import android.content.Context
import android.content.SharedPreferences
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Keeps the layer switches of the map on this phone, so the map opens the way the user left it.
 * Reads and writes run off the main thread.
 */
interface MapLayerStore {
    /** The saved layers, or the defaults when nothing is saved or the read fails. */
    suspend fun load(): MapLayers

    /** Saves [layers]. A failed save is dropped: the switches still work for this visit. */
    suspend fun save(layers: MapLayers)
}

/** [MapLayerStore] in private shared preferences of the app. */
class SharedPreferencesMapLayerStore @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val io: CoroutineDispatcher,
) : MapLayerStore {

    private fun prefs(): SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override suspend fun load(): MapLayers = withContext(io) {
        try {
            val p = prefs()
            val d = MapLayers()
            MapLayers(
                cells = p.getBoolean(KEY_CELLS, d.cells),
                path = p.getBoolean(KEY_PATH, d.path),
                incidents = p.getBoolean(KEY_INCIDENTS, d.incidents),
                places = p.getBoolean(KEY_PLACES, d.places),
                history = p.getBoolean(KEY_HISTORY, d.history),
            )
        } catch (_: RuntimeException) {
            MapLayers()
        }
    }

    override suspend fun save(layers: MapLayers) {
        withContext(io) {
            try {
                prefs().edit()
                    .putBoolean(KEY_CELLS, layers.cells)
                    .putBoolean(KEY_PATH, layers.path)
                    .putBoolean(KEY_INCIDENTS, layers.incidents)
                    .putBoolean(KEY_PLACES, layers.places)
                    .putBoolean(KEY_HISTORY, layers.history)
                    .apply()
            } catch (_: RuntimeException) {
                // The switches still apply for this visit.
            }
        }
    }

    private companion object {
        const val FILE = "map_layers"
        const val KEY_CELLS = "cells"
        const val KEY_PATH = "path"
        const val KEY_INCIDENTS = "incidents"
        const val KEY_PLACES = "places"
        const val KEY_HISTORY = "history"
    }
}

/** The result of adding a place at a point. */
sealed interface PlaceWriteResult {
    /** The place is saved under [id]. */
    data class Saved(val id: String) : PlaceWriteResult

    /** The store holds the most places that it can. */
    data object Full : PlaceWriteResult

    /** The store could not save the place. */
    data object Failed : PlaceWriteResult
}

/**
 * Adds a place of the user at a point of the map. The place store belongs to the place rules: a
 * saved place applies at the next location fix, like a place that the rules screen adds.
 */
interface MapPlaceWriter {
    /** Saves a place called [name] at [at], with [level] and [radiusM] metres of radius. */
    suspend fun add(name: String, at: MapPosition, level: Level, radiusM: Int): PlaceWriteResult
}
