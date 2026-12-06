package dev.nightjar.mast.ui.map.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.map.R
import dev.nightjar.mast.ui.map.basemap.BaseMapRules
import dev.nightjar.mast.ui.map.basemap.BaseMapUiState
import dev.nightjar.mast.ui.map.basemap.EmptyAreaReason
import dev.nightjar.mast.ui.map.basemap.MapTilesUiState
import dev.nightjar.mast.ui.map.basemap.OfflineBaseMapView
import dev.nightjar.mast.ui.map.basemap.VisibleBounds
import dev.nightjar.mast.ui.map.basemap.VisibleBoundsRules

/**
 * The offline base map under the overlay. It draws the stored area that reaches into the view, from
 * local tile files, and draws nothing when no stored area does.
 *
 * The area on screen plans its own tiles once for each camera-settle event: the first layout, a zoom
 * step, a finger lift after a drag ([settleTick]), and a new position of the followed phone.
 *
 * @param onCoverage Tells whether a stored area is under the view. A map without tiles still works.
 */
@Composable
internal fun BaseMapSurface(
    camera: ViewCamera,
    size: DpSize,
    layers: BaseMapUiState,
    tiles: MapTilesUiState,
    settleTick: Int,
    onAreaShown: (Long) -> Unit,
    onCameraSettled: (VisibleBounds, Int) -> Unit,
    onCoverage: (Boolean, EmptyAreaReason) -> Unit,
) {
    val ready = (layers as? BaseMapUiState.Ready)?.baseMap
    val metres = metresPerDp(camera.zoom, camera.lat)
    // The base map draws where any stored area reaches into the view, not only under the centre.
    val view = VisibleBoundsRules.of(camera.lat, camera.lon, metres, size.width.value, size.height.value)
    val area = ready?.let {
        if (view != null) {
            BaseMapRules.coveringView(it.areas, view, camera.zoom)
        } else {
            BaseMapRules.covering(it.areas, camera.lat, camera.lon, camera.zoom)
        }
    }
    if (area != null) LaunchedEffect(area.id) { onAreaShown(area.id) }
    val latestCamera by rememberUpdatedState(camera)
    val latestSettled by rememberUpdatedState(onCameraSettled)
    LaunchedEffect(settleTick, camera.zoom, size) {
        val at = latestCamera
        val bounds = VisibleBoundsRules.of(at.lat, at.lon, metresPerDp(at.zoom, at.lat), size.width.value, size.height.value)
        if (bounds != null) latestSettled(bounds, BaseMapRules.mapLibreZoom(at.zoom).toInt())
    }
    val latestCoverage by rememberUpdatedState(onCoverage)
    LaunchedEffect(ready != null, area?.id, tiles.reason) { latestCoverage(area != null || ready == null, tiles.reason) }
    Box(Modifier.fillMaxSize()) {
        if (ready != null && area != null) {
            OfflineBaseMapView(
                style = ready.style,
                latitude = camera.lat,
                longitude = camera.lon,
                zoom = camera.zoom,
                modifier = Modifier.fillMaxSize(),
            )
            Text(
                text = stringResource(R.string.map_attribution),
                style = NjMastTheme.type.chartAxis,
                color = NjMastTheme.colors.text2,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .background(NjMastTheme.colors.surface1)
                    .padding(horizontal = 4.dp),
            )
        }
    }
}

/** The line under the map while the shown area has no map tiles, for the reason the area is empty. */
internal fun emptyAreaText(reason: EmptyAreaReason): Int = when (reason) {
    EmptyAreaReason.DOWNLOAD_RUNNING -> R.string.map_empty_download_running
    EmptyAreaReason.NO_CONNECTION -> R.string.map_empty_no_connection
    EmptyAreaReason.NOT_DOWNLOADED -> R.string.map_empty_not_downloaded
    EmptyAreaReason.SERVER_NOT_SET -> R.string.map_empty_server_not_set
    EmptyAreaReason.SOURCE_UNAVAILABLE -> R.string.map_empty_source_unavailable
}
