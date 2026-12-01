package dev.nightjar.mast.app.wiring.downloader

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.downloader.DownloaderGraph
import dev.nightjar.mast.downloader.tiles.auto.work.AutoMapStatus
import dev.nightjar.mast.downloader.tiles.auto.work.MapPlanResult
import dev.nightjar.mast.downloader.tiles.plan.BoxKind
import dev.nightjar.mast.downloader.tiles.plan.CircleArea
import dev.nightjar.mast.downloader.tiles.provide.LocalStyle
import dev.nightjar.mast.downloader.tiles.provide.OfflineTileProvider
import dev.nightjar.mast.downloader.tiles.provide.StoredBox
import dev.nightjar.mast.ui.map.basemap.MapTilesPlan
import dev.nightjar.mast.ui.map.basemap.MapTilesPort
import dev.nightjar.mast.ui.map.basemap.OfflineArea
import dev.nightjar.mast.ui.map.basemap.OfflineBaseMap
import dev.nightjar.mast.ui.map.basemap.OfflineBaseMapSource
import dev.nightjar.mast.ui.map.basemap.OfflineCircle
import java.io.File
import javax.inject.Provider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * The offline base map of the map screen, from the stored map boxes: the complete ones, and the ones
 * that still download, with the tiles they hold now. The style is the
 * bundled template rewritten by [LocalStyle] so it reads only the local MBTiles files. No URL in
 * it names a network host, whatever host the tiles were downloaded from.
 */
class TileProviderBaseMapSource(
    private val tiles: () -> OfflineTileProvider,
    private val template: () -> String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : OfflineBaseMapSource {

    override val baseMap: Flow<OfflineBaseMap?>
        get() = tiles().boxes()
            .map { boxes -> baseMapOf(boxes, tiles().readableFiles(boxes), template) }
            .distinctUntilChanged()
            .flowOn(io)

    override suspend fun markUsed(id: Long) {
        tiles().markUsed(id)
    }

    internal companion object {
        /**
         * The glyphs URL: one folder per font of the label font stack, one file per 256-code range.
         * Ideographs, kana and hangul use the system font and need no file.
         */
        const val GLYPHS: String = "asset://map/glyphs/{fontstack}/{range}.pbf"

        /** The circle that an automatic circle box holds, or null for any other box. */
        fun circleOf(box: StoredBox): OfflineCircle? =
            if (box.kind == BoxKind.AutoBox && CircleArea.isCircleBox(box.box)) {
                OfflineCircle(CircleArea.centreLat(box.box), CircleArea.centreLon(box.box), CircleArea.PLAN_RADIUS_KM)
            } else {
                null
            }

        /** The base map of the readable boxes that have a file, or null when none has. */
        fun baseMapOf(boxes: List<StoredBox>, files: List<File>, template: () -> String): OfflineBaseMap? {
            if (files.isEmpty()) return null
            val present = files.toSet()
            val areas = boxes.filter { it.readable && it.file in present }.map { box ->
                OfflineArea(
                    id = box.id,
                    south = box.box.south,
                    west = box.box.west,
                    north = box.box.north,
                    east = box.box.east,
                    zooms = box.zooms,
                    circle = circleOf(box),
                )
            }
            if (areas.isEmpty()) return null
            // A box that still downloads carries its stored tile count in the style. Each progress save
            // changes it, and the map reloads only that source. No timer: the progress save is the event.
            val revisions = boxes.filter { it.readable && !it.complete && it.file in present }
                .associate { it.file to it.doneTiles.toLong() }
            return OfflineBaseMap(style = LocalStyle.rewrite(template(), files, GLYPHS, revisions = revisions), areas = areas)
        }
    }
}

/** Maps the downloader's answer to the map screen's answer. Pure, for tests. */
internal fun planOf(result: MapPlanResult): MapTilesPlan = when (result) {
    MapPlanResult.Queued -> MapTilesPlan.QUEUED
    MapPlanResult.Covered -> MapTilesPlan.COVERED
    MapPlanResult.Ignored -> MapTilesPlan.IGNORED
    MapPlanResult.HostNotSet -> MapTilesPlan.HOST_NOT_SET
}

/** What the map tiles port needs from the downloader. A seam for tests. */
internal interface MapTilePlanner {
    /** True while a map download runs. */
    val downloading: Flow<Boolean>

    /** True while the tile source has no map for the area. */
    val sourceUnavailable: Flow<Boolean> get() = flowOf(false)

    suspend fun aroundFix(lat: Double, lon: Double, accuracyMetres: Double?): MapPlanResult

    suspend fun visibleArea(south: Double, west: Double, north: Double, east: Double, zoom: Int): MapPlanResult
}

/** The downloader graph as a [MapTilePlanner]. The graph is built on first use, never when injected. */
internal class GraphMapTilePlanner(private val graph: Provider<DownloaderGraph>) : MapTilePlanner {
    override val downloading: Flow<Boolean> = flow {
        emitAll(graph.get().autoMap.status.map { it is AutoMapStatus.Downloading }.distinctUntilChanged())
    }

    override val sourceUnavailable: Flow<Boolean> = flow {
        emitAll(graph.get().autoMap.status.map { it is AutoMapStatus.SourceUnavailable }.distinctUntilChanged())
    }

    override suspend fun aroundFix(lat: Double, lon: Double, accuracyMetres: Double?): MapPlanResult =
        graph.get().planAroundMapFix(lat, lon, accuracyMetres)

    override suspend fun visibleArea(south: Double, west: Double, north: Double, east: Double, zoom: Int): MapPlanResult =
        graph.get().planVisibleMapArea(south, west, north, east, zoom)
}

/**
 * The map screen's own tile input. It passes the position that the map shows, a mock position too,
 * and the area on screen to the downloader, off the main thread. It plans tiles only: the recorder,
 * the towers, the places and the detectors never see this input.
 */
internal class DownloaderMapTilesPort(
    private val planner: MapTilePlanner,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : MapTilesPort {
    override val downloading: Flow<Boolean> get() = planner.downloading
    override val sourceUnavailable: Flow<Boolean> get() = planner.sourceUnavailable

    override suspend fun planAroundFix(latitude: Double, longitude: Double, accuracyMetres: Double?): MapTilesPlan =
        withContext(io) { planOf(planner.aroundFix(latitude, longitude, accuracyMetres)) }

    override suspend fun planVisibleArea(south: Double, west: Double, north: Double, east: Double, zoom: Int): MapTilesPlan =
        withContext(io) { planOf(planner.visibleArea(south, west, north, east, zoom)) }
}

/** Binds the offline base map source and the map tiles input of the map screen. */
@Module
@InstallIn(SingletonComponent::class)
object OfflineBaseMapWiringModule {
    private const val TEMPLATE_ASSET = "map/base_style.json"

    @Provides
    fun mapTilesPort(graph: Provider<DownloaderGraph>): MapTilesPort =
        DownloaderMapTilesPort(GraphMapTilePlanner(graph))

    @Provides
    fun offlineBaseMapSource(
        @ApplicationContext context: Context,
        tiles: Provider<OfflineTileProvider>,
    ): OfflineBaseMapSource {
        val assets = context.assets
        val template by lazy { assets.open(TEMPLATE_ASSET).bufferedReader().use { it.readText() } }
        return TileProviderBaseMapSource(tiles = { tiles.get() }, template = { template })
    }
}
