package dev.nightjar.mast.ui.design.chart.tower

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier

/**
 * The base map slot of [TowerMap]: streets, water and labels under the overlay.
 *
 * The design module never draws the base map and never loads tiles. The map module implements
 * this slot with MapLibre, which loads tiles from the one allowed tile host. It must set its camera
 * from [camera] so that the overlay lines up with the streets.
 */
@Stable
interface MapTileSource {
    /** Draws the base map for [camera] in the space of [modifier]. */
    @Composable
    fun BaseMap(camera: MapCamera, modifier: Modifier)
}

/**
 * A base map that draws nothing: the overlay shows on a transparent background. Screenshot goldens
 * and previews use it.
 */
object EmptyMapTileSource : MapTileSource {
    @Composable
    override fun BaseMap(camera: MapCamera, modifier: Modifier) = Unit
}
