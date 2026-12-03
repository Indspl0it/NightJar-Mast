package dev.nightjar.mast.ui.map.basemap

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.HeatmapLayer
import org.maplibre.android.style.layers.HillshadeLayer
import org.maplibre.android.style.layers.Layer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.RasterLayer
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.VectorSource
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

/**
 * The offline base map under the tower overlay. MapLibre draws it from local files only: networking
 * is off before the view exists, the style holds only `pmtiles://file://` sources (and `mbtiles://`
 * sources for boxes that an earlier version downloaded), and the
 * logo, attribution and gestures are off (the screen shows the attribution and handles gestures).
 *
 * @param style the style with its colour tokens; this fills them from the theme.
 * @param zoom the screen zoom (256 dp tile convention).
 */
@Composable
fun OfflineBaseMapView(style: String, latitude: Double, longitude: Double, zoom: Int, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val colors = NjMastTheme.colors
    // The palette changes only with the theme, so it is built once and not on each camera frame.
    val palette = remember(colors) {
        mapOf(
            // Calm basemap: land one step above the screen, water at the screen tone, roads one and two
            // steps above the land, so the cell marks stand out. Labels are few and quiet.
            "bg" to colors.bg.toArgb(),
            "land" to colors.surface1.toArgb(),
            "water" to colors.bg.toArgb(),
            "road" to colors.surface2.toArgb(),
            "road_major" to colors.surface3.toArgb(),
            "building" to colors.surface2.toArgb(),
            "label" to colors.text3.toArgb(),
            "label_major" to colors.text2.toArgb(),
        )
    }
    // The first language of the phone picks the label names; a change of language rebuilds the style.
    val locale = LocalConfiguration.current.locales.get(0) ?: Locale.ROOT
    // The system fonts shape the Indic, Southeast Asian and Tibetan labels. The phone fonts are read
    // once, off the main thread. Until then, and on a phone with no such font, the labels use the
    // glyph files and the Latin fallback.
    val faces by produceState(FontFaceSet.NONE) {
        value = try {
            SystemFontFaces.load()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            FontFaceSet.NONE
        }
    }
    val themed = remember(style, palette, locale, faces) {
        MapLabels.localized(BaseMapRules.themed(style, palette), locale, faces)
    }
    val holder = remember { MapHolder() }
    val mapView = remember { createMapView(context, holder) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) mapView.onPause()
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) mapView.onStop()
            mapView.onDestroy()
        }
    }
    AndroidView(
        factory = { mapView },
        modifier = modifier,
        update = {
            holder.show(themed, LatLng(latitude, longitude), BaseMapRules.mapLibreZoom(zoom))
        },
    )
}

/** Keeps the map, and applies the latest style and camera once the map is ready. */
private class MapHolder {
    private var map: MapLibreMap? = null
    private var appliedStyle: String? = null
    private val nudges = HashMap<String, Boolean>()
    private var style: String? = null
    private var target: LatLng? = null
    private var zoom: Double = 0.0
    private var appliedTarget: LatLng? = null
    private var appliedZoom: Double = Double.NaN

    /** Loads the whole style and forgets the source nudges. */
    private fun loadWholeStyle(map: MapLibreMap, next: String) {
        appliedStyle = next
        nudges.clear()
        map.setStyle(Style.Builder().fromJson(next))
    }

    /**
     * Only the tile revision of some sources changed: boxes that still download stored new tiles. A
     * MapLibre vector source cannot change its URL, so each of these sources is replaced: its layers
     * are taken out, the source is removed and added again with its tile file URL in the other of two
     * forms that name the same file, and the layers go back at their old positions. The new source
     * reads the tiles stored since, and the rest of the style stays on screen. When the style is not
     * loaded, a source is missing or a replacement fails, the whole style loads.
     */
    private fun reloadSources(map: MapLibreMap, next: String, updates: List<SourceUpdate>) {
        val loaded = map.style?.takeIf { it.isFullyLoaded }
        if (loaded == null || updates.any { loaded.getSourceAs<VectorSource>(it.id) == null }) {
            loadWholeStyle(map, next)
            return
        }
        for (update in updates) {
            val odd = !(nudges[update.id] ?: false)
            if (!replaceSource(loaded, update.id, StyleRefresh.nudged(update.url, odd))) {
                loadWholeStyle(map, next)
                return
            }
            nudges[update.id] = odd
        }
        appliedStyle = next
    }

    /** Replaces the vector source [id] with one that reads [url], and keeps its layers in order. */
    private fun replaceSource(style: Style, id: String, url: String): Boolean = try {
        val layers = style.layers.withIndex().filter { (_, layer) -> sourceIdOf(layer) == id }
        layers.forEach { (_, layer) -> style.removeLayer(layer) }
        style.removeSource(id)
        style.addSource(VectorSource(id, url))
        layers.forEach { (index, layer) -> style.addLayerAt(layer, index) }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        NjLog.w(TAG, "The map source reload failed (${e.javaClass.simpleName}); the whole style loads.")
        false
    }

    private fun sourceIdOf(layer: Layer): String? = when (layer) {
        is FillLayer -> layer.sourceId
        is LineLayer -> layer.sourceId
        is SymbolLayer -> layer.sourceId
        is CircleLayer -> layer.sourceId
        is FillExtrusionLayer -> layer.sourceId
        is HeatmapLayer -> layer.sourceId
        is RasterLayer -> layer.sourceId
        is HillshadeLayer -> layer.sourceId
        else -> null
    }

    private companion object {
        const val TAG = "NjMapStyle"
    }

    fun ready(map: MapLibreMap) {
        this.map = map
        map.uiSettings.apply {
            setAllGesturesEnabled(false)
            isLogoEnabled = false
            isAttributionEnabled = false
            isCompassEnabled = false
        }
        apply()
    }

    fun show(style: String, target: LatLng, zoom: Double) {
        this.style = style
        this.target = target
        this.zoom = zoom
        apply()
    }

    private fun apply() {
        val map = map ?: return
        val next = style
        if (next != null) {
            when (val change = StyleRefresh.diff(appliedStyle, next)) {
                StyleChange.None -> Unit
                StyleChange.Full -> loadWholeStyle(map, next)
                is StyleChange.Sources -> reloadSources(map, next, change.updates)
            }
        }
        val at = target ?: return
        // The view calls this on each camera frame. A frame with the same camera sets nothing.
        if (at == appliedTarget && zoom == appliedZoom) return
        appliedTarget = at
        appliedZoom = zoom
        map.cameraPosition = CameraPosition.Builder().target(at).zoom(zoom).build()
    }
}

private fun createMapView(context: Context, holder: MapHolder): MapView {
    MapLibre.getInstance(context)
    // The base map reads only local files: MapLibre never opens a connection.
    MapLibre.setConnected(false)
    // Ideographs, kana and hangul come from the system font, so no glyph file is needed for them.
    val options = MapLibreMapOptions.createFromAttributes(context).localIdeographFontFamily(MapLabels.LOCAL_IDEOGRAPH_FAMILY)
    return MapView(context, options).apply {
        onCreate(null)
        getMapAsync { holder.ready(it) }
    }
}
