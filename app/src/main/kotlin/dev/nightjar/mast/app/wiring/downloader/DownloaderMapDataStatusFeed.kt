package dev.nightjar.mast.app.wiring.downloader

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.read.MapDataStatus
import dev.nightjar.mast.core.api.read.MapDataStatusFeed
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.downloader.DownloaderGraph
import dev.nightjar.mast.downloader.tiles.auto.work.AutoMapStatus
import dev.nightjar.mast.downloader.tiles.auto.work.GridLabel
import dev.nightjar.mast.downloader.tiles.fetch.TileFetchJob
import dev.nightjar.mast.downloader.tiles.provide.StoredBox
import dev.nightjar.mast.ui.map.basemap.NetworkStatus
import javax.inject.Provider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn

/**
 * The state of the offline map data for the map screen, from the downloader: the automatic download
 * status, the stored map boxes and the connection of the phone. It is event-driven: a new value comes
 * with each status change, each change of the box table and each connection change. No timer runs.
 *
 * The downloader graph is built on the first collect, never when the feed is injected, and off the
 * main thread.
 */
internal class DownloaderMapDataStatusFeed(
    private val graph: Provider<DownloaderGraph>,
    private val network: NetworkStatus,
    private val io: CoroutineDispatcher,
) : MapDataStatusFeed {

    override fun status(): Flow<MapDataStatus> = flow {
        val downloader = graph.get()
        if (!downloader.mapTilesConfigured) {
            emitAll(flowOf(MapDataStatus.Unavailable))
            return@flow
        }
        emitAll(
            combine(downloader.autoMap.status, downloader.tiles.boxes(), network.online) { auto, boxes, online ->
                mapDataStatusOf(auto, boxes, online)
            },
        )
    }.distinctUntilChanged().flowOn(io)
}

/**
 * The map data state from the automatic download [auto], the stored [boxes] and the connection
 * [online]. Pure, for tests.
 *
 * - A download that runs names its area by the centre of its box ("12°N 77°E") with its progress.
 *   A box that is gone from the table (removed while the status still names it) reads as not
 *   downloaded: its data is not on the phone.
 * - A failed tile write reports the storage that the rest of the box needs.
 * - A tile source with no map for the area is unavailable.
 * - Waiting work, or work that is planned and has not run yet, is not downloaded; [online] tells
 *   whether the download can start now or waits for a connection.
 * - With no work left, the data is ready when at least one box holds tiles the map can draw.
 */
internal fun mapDataStatusOf(auto: AutoMapStatus, boxes: List<StoredBox>, online: Boolean): MapDataStatus = when (auto) {
    is AutoMapStatus.Downloading -> boxes.firstOrNull { it.id == auto.boxId }
        ?.let { MapDataStatus.Downloading(GridLabel.centre(it.box), percentOf(auto.doneTiles, auto.totalTiles)) }
        ?: MapDataStatus.NotDownloaded(online)
    is AutoMapStatus.NeedsStorage -> MapDataStatus.NeedsStorage(auto.bytes)
    AutoMapStatus.SourceUnavailable -> MapDataStatus.Unavailable
    AutoMapStatus.Waiting -> MapDataStatus.NotDownloaded(online)
    AutoMapStatus.Idle -> when {
        boxes.any { it.pending() } -> MapDataStatus.NotDownloaded(online)
        boxes.any { it.readable } -> MapDataStatus.Ready
        else -> MapDataStatus.NotDownloaded(online)
    }
}

/** True when the box still has tiles to fetch: not complete and not stopped at the size limit. */
private fun StoredBox.pending(): Boolean = !complete && state != TileFetchJob.STATE_PARTIAL

/** The progress from 0 to 100. A total of 0 or less reads as 0; a count above the total reads as 100. */
internal fun percentOf(done: Int, total: Int): Int =
    if (total <= 0) 0 else (done.toLong().coerceAtLeast(0L) * PERCENT_MAX / total).toInt().coerceIn(0, PERCENT_MAX)

private const val PERCENT_MAX = 100

/** Binds the map data state of the map screen to the downloader. */
@Module
@InstallIn(SingletonComponent::class)
object MapDataStatusWiringModule {
    @Provides
    fun mapDataStatusFeed(
        graph: Provider<DownloaderGraph>,
        network: NetworkStatus,
        @IoDispatcher io: CoroutineDispatcher,
    ): MapDataStatusFeed = DownloaderMapDataStatusFeed(graph, network, io)
}
