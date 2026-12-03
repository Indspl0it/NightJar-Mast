package dev.nightjar.mast.ui.map.basemap

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import java.util.Optional
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** One stored map area whose data is on the phone: a region file or a box of an earlier version. Grid values only. */
data class OfflineArea(
    val id: Long,
    val south: Double,
    val west: Double,
    val north: Double,
    val east: Double,
    /** The lowest and highest tile zoom of the stored tiles. */
    val zooms: IntRange,
    /** The circle that the area holds inside its box, or null when the area is the whole box. */
    val circle: OfflineCircle? = null,
) {
    /** True when the area holds the point: the circle for a circle area, the box for any other. */
    fun contains(lat: Double, lon: Double): Boolean =
        lat in south..north && lon in west..east && (circle == null || circle.distanceKm(lat, lon) <= circle.radiusKm)

    /** True when the area holds some part of the view box. The circle holds the part within its radius. */
    fun intersects(view: VisibleBounds): Boolean {
        if (view.north < south || view.south > north || view.east < west || view.west > east) return false
        val c = circle ?: return true
        val nearLat = c.latitude.coerceIn(view.south, view.north)
        val nearLon = c.longitude.coerceIn(view.west, view.east)
        return c.distanceKm(nearLat, nearLon) <= c.radiusKm
    }
}

/** A circle of [radiusKm] around a centre. Grid values only. */
data class OfflineCircle(val latitude: Double, val longitude: Double, val radiusKm: Double) {
    /** The great-circle distance from the centre to the point, in kilometres. */
    fun distanceKm(lat: Double, lon: Double): Double {
        val p1 = Math.toRadians(latitude)
        val p2 = Math.toRadians(lat)
        val a = Math.sin((p2 - p1) / 2).let { it * it } +
            Math.cos(p1) * Math.cos(p2) * Math.sin(Math.toRadians(lon - longitude) / 2).let { it * it }
        return 2 * EARTH_RADIUS_KM * Math.asin(Math.sqrt(a.coerceIn(0.0, 1.0)))
    }

    private companion object {
        const val EARTH_RADIUS_KM = 6_371.0088
    }
}

/**
 * The offline base map: a MapLibre style that reads only local tile files, and the areas that the
 * files cover. Colours in the style are tokens such as `"@water"`; the map screen fills them from
 * the theme (see [BaseMapRules.themed]).
 */
data class OfflineBaseMap(
    val style: String,
    val areas: List<OfflineArea>,
    /** True while the style also reads boxes that an earlier version downloaded: the attribution then names their source. */
    val legacySources: Boolean = false,
)

/**
 * The source of the offline base map. [baseMap] is null when no region or box is stored. It never gives a
 * network URL.
 */
interface OfflineBaseMapSource {
    val baseMap: Flow<OfflineBaseMap?>

    /** Records that the map showed area [id], so the size limit removes it last. */
    suspend fun markUsed(id: Long)
}

/** The base map rules. Pure, for tests. */
object BaseMapRules {
    /**
     * The MapLibre zoom of a screen zoom. The screen uses the 256 dp tile convention, MapLibre
     * uses 512, so MapLibre is one level lower.
     */
    fun mapLibreZoom(zoom: Int): Double = (zoom - 1).coerceAtLeast(0).toDouble()

    /**
     * The newest stored area that holds the point at screen [zoom], or null. Above the highest
     * stored zoom MapLibre scales the tiles up, so only the lowest zoom limits it.
     */
    fun covering(areas: List<OfflineArea>, lat: Double, lon: Double, zoom: Int): OfflineArea? {
        val tileZoom = mapLibreZoom(zoom).toInt()
        return areas.filter { it.contains(lat, lon) && tileZoom >= it.zooms.first }.maxByOrNull { it.id }
    }

    /**
     * The newest stored area that holds some part of the [view] at screen [zoom], or null. The map
     * draws wherever any stored area reaches into the view, not only under the centre.
     */
    fun coveringView(areas: List<OfflineArea>, view: VisibleBounds, zoom: Int): OfflineArea? {
        val tileZoom = mapLibreZoom(zoom).toInt()
        return areas.filter { it.intersects(view) && tileZoom >= it.zooms.first }.maxByOrNull { it.id }
    }

    /**
     * [style] with each colour token `"@name"` replaced by the `#rrggbb` colour of [palette].
     * A token not in the palette stays, and MapLibre ignores that paint value.
     */
    fun themed(style: String, palette: Map<String, Int>): String {
        var out = style
        for ((name, argb) in palette) {
            out = out.replace("\"@$name\"", "\"" + hex(argb) + "\"")
        }
        return out
    }

    /** The `#rrggbb` form of an ARGB colour. */
    fun hex(argb: Int): String = "#" + (argb and RGB_MASK).toString(HEX_RADIX).padStart(RGB_DIGITS, '0')

    private const val RGB_MASK = 0xFFFFFF
    private const val HEX_RADIX = 16
    private const val RGB_DIGITS = 6
}

/** The base map state of the map screen. */
sealed interface BaseMapUiState {
    /** No base map: no source, no stored area, or the source failed. */
    data object None : BaseMapUiState

    data class Ready(val baseMap: OfflineBaseMap) : BaseMapUiState
}

/** Gives the map screen the offline base map and records which areas it shows. */
@HiltViewModel
class BaseMapViewModel internal constructor(private val source: OfflineBaseMapSource?) : ViewModel() {

    @Inject
    constructor(source: Optional<OfflineBaseMapSource>) : this(source.orElse(null))

    private val marked = HashSet<Long>()

    val uiState: StateFlow<BaseMapUiState> = (source?.baseMap ?: flowOf(null))
        .map { map -> if (map == null || map.areas.isEmpty()) BaseMapUiState.None else BaseMapUiState.Ready(map) }
        .catch { e ->
            if (e is CancellationException) throw e
            emit(BaseMapUiState.None)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), BaseMapUiState.None)

    /** Records once per screen visit that the map showed area [id]. */
    fun onAreaShown(id: Long) {
        val port = source ?: return
        if (!marked.add(id)) return
        viewModelScope.launch {
            try {
                port.markUsed(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Only the removal hint of Settings depends on it; try again on the next visit.
                marked.remove(id)
            }
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

/** Declares the optional offline base map source. */
@Module
@InstallIn(SingletonComponent::class)
interface BaseMapInputs {
    @BindsOptionalOf
    fun offlineBaseMapSource(): OfflineBaseMapSource
}
