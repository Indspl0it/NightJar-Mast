package dev.nightjar.mast.app.wiring.downloader

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.downloader.DownloaderGraph
import dev.nightjar.mast.downloader.legacy.LegacyBox
import dev.nightjar.mast.downloader.legacy.LegacyTileBoxes
import dev.nightjar.mast.downloader.regions.RegionFileRef
import dev.nightjar.mast.downloader.regions.RegionMapController
import dev.nightjar.mast.downloader.regions.RegionPlanResult
import dev.nightjar.mast.downloader.regions.RegionStatus
import dev.nightjar.mast.downloader.tiles.provide.LocalStyle
import dev.nightjar.mast.store.api.MapRegionRow
import dev.nightjar.mast.ui.map.basemap.MapTilesPlan
import dev.nightjar.mast.ui.map.basemap.MapTilesPort
import dev.nightjar.mast.ui.map.basemap.OfflineArea
import dev.nightjar.mast.ui.map.basemap.OfflineBaseMap
import dev.nightjar.mast.ui.map.basemap.OfflineBaseMapSource
import java.io.File
import javax.inject.Provider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * The offline base map of the map screen, from the complete region files and from the boxes that an
 * earlier version downloaded and no complete region covers yet. The style is the bundled template
 * rewritten by [LocalStyle] so it reads only local files: `pmtiles://file://` for a region file,
 * `mbtiles://` for an old box. No URL in it names a network host. A new complete region, a removed
 * region and a deleted old box each give a new style, so the map reloads on the region set flow.
 */
class RegionBaseMapSource(
    private val regions: () -> RegionMapController,
    private val legacy: () -> LegacyTileBoxes,
    private val template: () -> String,
    private val legacyTemplate: () -> String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : OfflineBaseMapSource {

    @Volatile
    private var regionOfAreaId: Map<Long, String> = emptyMap()

    override val baseMap: Flow<OfflineBaseMap?>
        get() = combine(regions().rows(), legacy().boxes()) { rows, boxes ->
            val controller = regions()
            val complete = controller.completeFiles(rows)
            regionOfAreaId = complete.associate { RegionAreaIds.of(it.regionId) to it.regionId }
            baseMapOf(rows, complete, boxes, legacy().readableFiles(boxes), template, legacyTemplate)
        }
            .distinctUntilChanged()
            .flowOn(io)

    override suspend fun markUsed(id: Long) {
        regionOfAreaId[id]?.let { regions().markUsed(it) }
    }

    internal companion object {
        /**
         * The glyphs URL: one folder per font of the label font stack, one file per 256-code range.
         * Ideographs, kana and hangul use the system font and need no file.
         */
        const val GLYPHS: String = "asset://map/glyphs/{fontstack}/{range}.pbf"

        /** The highest zoom that a region file holds. Above it MapLibre scales the tiles up. */
        const val REGION_MAX_ZOOM: Int = 15

        /**
         * The base map of the complete region files and the readable old boxes that have a file, or null
         * when none has. A region file is the base of its area: it draws over an old box that it covers.
         */
        fun baseMapOf(
            rows: List<MapRegionRow>,
            regionFiles: List<RegionFileRef>,
            boxes: List<LegacyBox>,
            legacyFiles: List<File>,
            template: () -> String,
            legacyTemplate: () -> String,
        ): OfflineBaseMap? {
            val byId = rows.filter { it.state == MapRegionRow.STATE_COMPLETE }.associateBy { it.id }
            val regionAreas = regionFiles.mapNotNull { ref ->
                val row = byId[ref.regionId] ?: return@mapNotNull null
                OfflineArea(
                    id = RegionAreaIds.of(ref.regionId),
                    south = row.south,
                    west = row.west,
                    north = row.north,
                    east = row.east,
                    zooms = 0..REGION_MAX_ZOOM,
                )
            }
            val present = legacyFiles.toSet()
            val legacyAreas = boxes.filter { it.readable && it.file in present }.map { box ->
                OfflineArea(
                    id = box.id,
                    south = box.box.south,
                    west = box.box.west,
                    north = box.box.north,
                    east = box.box.east,
                    zooms = box.minZoom..box.maxZoom,
                )
            }
            val areas = legacyAreas + regionAreas
            if (areas.isEmpty()) return null
            val style = LocalStyle.rewriteCombined(
                regionTemplate = template(),
                regionFiles = regionFiles.map { it.file },
                legacyTemplate = legacyTemplate(),
                legacyFiles = legacyFiles,
                glyphs = GLYPHS,
            )
            return OfflineBaseMap(style = style, areas = areas, legacySources = legacyFiles.isNotEmpty())
        }
    }
}

/**
 * The map screen keys an area by a number. A region file gets a stable number from its region id, in
 * a range above every old box id, so a region file draws over an old box where both reach the view.
 */
internal object RegionAreaIds {
    private const val FNV_OFFSET = -3750763034362895579L
    private const val FNV_PRIME = 1099511628211L
    private const val LOW_47_BITS = 0x7FFF_FFFF_FFFFL
    private const val OLD_BOX_LIMIT = 1L shl 40

    /** The number of region [regionId]: at least 2^40, the same for the same id on every run. */
    fun of(regionId: String): Long {
        var hash = FNV_OFFSET
        for (byte in regionId.toByteArray(Charsets.UTF_8)) {
            hash = (hash xor (byte.toLong() and 0xFF)) * FNV_PRIME
        }
        return (hash and LOW_47_BITS) or OLD_BOX_LIMIT
    }
}

/** Maps the downloader's answer to the map screen's answer. Pure, for tests. */
internal fun planOf(result: RegionPlanResult): MapTilesPlan = when (result) {
    RegionPlanResult.Queued -> MapTilesPlan.QUEUED
    RegionPlanResult.Covered -> MapTilesPlan.COVERED
    RegionPlanResult.Ignored -> MapTilesPlan.IGNORED
    RegionPlanResult.HostNotSet -> MapTilesPlan.HOST_NOT_SET
    RegionPlanResult.NoRegion -> MapTilesPlan.NO_REGION
    // The file of this build did not match its hash. Settings offers "Download again".
    RegionPlanResult.FailedCheck -> MapTilesPlan.FAILED_CHECK
}

/** What the map tiles port needs from the downloader. A seam for tests. */
internal interface MapTilePlanner {
    /** True while a region file downloads. */
    val downloading: Flow<Boolean>

    /** True while the list of regions did not pass its checks or a request was blocked. */
    val sourceUnavailable: Flow<Boolean>

    /** True while the region of the map position has a file that failed its hash check. */
    val fileFailed: Flow<Boolean>

    suspend fun aroundFix(lat: Double, lon: Double, accuracyMetres: Double?): RegionPlanResult
}

/** The downloader graph as a [MapTilePlanner]. The graph is built on first use, never when injected. */
internal class GraphMapTilePlanner(private val graph: Provider<DownloaderGraph>) : MapTilePlanner {
    override val downloading: Flow<Boolean> = flow {
        emitAll(graph.get().regionMap.status.map { it is RegionStatus.Downloading }.distinctUntilChanged())
    }

    override val sourceUnavailable: Flow<Boolean> = flow {
        emitAll(graph.get().regionMap.status.map { it == RegionStatus.Unavailable }.distinctUntilChanged())
    }

    override val fileFailed: Flow<Boolean> = flow {
        val map = graph.get().regionMap
        emitAll(
            combine(map.rows(), map.currentRegionId) { rows, current ->
                current != null && rows.any { it.id == current && it.state == MapRegionRow.STATE_CORRUPT }
            }.distinctUntilChanged(),
        )
    }

    override suspend fun aroundFix(lat: Double, lon: Double, accuracyMetres: Double?): RegionPlanResult =
        graph.get().planAroundMapFix(lat, lon, accuracyMetres)
}

/**
 * The map screen's own region input. It passes the position that the map shows, a mock position too,
 * to the downloader, off the main thread. It plans map regions only: the recorder, the towers, the
 * places and the detectors never see this input. The region is found offline.
 */
internal class DownloaderMapTilesPort(
    private val planner: MapTilePlanner,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : MapTilesPort {
    override val downloading: Flow<Boolean> get() = planner.downloading
    override val sourceUnavailable: Flow<Boolean> get() = planner.sourceUnavailable
    override val fileFailed: Flow<Boolean> get() = planner.fileFailed

    override suspend fun planAroundFix(latitude: Double, longitude: Double, accuracyMetres: Double?): MapTilesPlan =
        withContext(io) { planOf(planner.aroundFix(latitude, longitude, accuracyMetres)) }
}

/** Binds the offline base map source and the map tiles input of the map screen. */
@Module
@InstallIn(SingletonComponent::class)
object OfflineBaseMapWiringModule {
    private const val TEMPLATE_ASSET = "map/base_style.json"
    private const val LEGACY_TEMPLATE_ASSET = "map/base_style_legacy.json"

    @Provides
    fun mapTilesPort(graph: Provider<DownloaderGraph>): MapTilesPort =
        DownloaderMapTilesPort(GraphMapTilePlanner(graph))

    @Provides
    fun offlineBaseMapSource(
        @ApplicationContext context: Context,
        regions: Provider<RegionMapController>,
        legacy: Provider<LegacyTileBoxes>,
    ): OfflineBaseMapSource {
        val assets = context.assets
        val template by lazy { assets.open(TEMPLATE_ASSET).bufferedReader().use { it.readText() } }
        val legacyTemplate by lazy { assets.open(LEGACY_TEMPLATE_ASSET).bufferedReader().use { it.readText() } }
        return RegionBaseMapSource(
            regions = { regions.get() },
            legacy = { legacy.get() },
            template = { template },
            legacyTemplate = { legacyTemplate },
        )
    }
}
