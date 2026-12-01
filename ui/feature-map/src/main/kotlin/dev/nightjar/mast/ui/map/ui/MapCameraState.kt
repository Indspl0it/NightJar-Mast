package dev.nightjar.mast.ui.map.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue

/**
 * The map camera as three separate state values. Whoever reads [camera] redraws when the camera
 * moves, and nobody else does. The map screen passes it down as a function, so only the map stage
 * reads it: a pan or pinch frame does not redraw the sheet, the toolbar or the screen route.
 *
 * The camera is unset (null) until the first view is fitted to the data or to the phone.
 */
@Stable
internal class MapCameraState(
    latitude: Double = Double.NaN,
    longitude: Double = Double.NaN,
    zoom: Int = MapZoom.DEFAULT,
) {
    private var latitude by mutableDoubleStateOf(latitude)
    private var longitude by mutableDoubleStateOf(longitude)
    private var zoom by mutableIntStateOf(zoom)

    /** The current view, or null before the first fit. */
    val camera: ViewCamera?
        get() {
            val lat = latitude
            val lon = longitude
            return if (lat.isNaN() || lon.isNaN()) null else ViewCamera(lat, lon, zoom)
        }

    /** Moves the camera. It writes only the values that changed, so an equal camera draws nothing. */
    fun set(camera: ViewCamera) {
        if (latitude != camera.lat) latitude = camera.lat
        if (longitude != camera.lon) longitude = camera.lon
        if (zoom != camera.zoom) zoom = camera.zoom
    }

    companion object {
        /** Keeps the camera over a change of configuration and a restart of the process. */
        val Saver = listSaver<MapCameraState, Double>(
            save = { listOf(it.latitude, it.longitude, it.zoom.toDouble()) },
            restore = { MapCameraState(it[0], it[1], it[2].toInt()) },
        )
    }
}
