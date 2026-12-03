package dev.nightjar.mast.app.wiring.downloader

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.read.MapDataStatus
import dev.nightjar.mast.core.api.read.MapDataStatusFeed
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.downloader.DownloaderGraph
import dev.nightjar.mast.downloader.regions.RegionStatus
import dev.nightjar.mast.store.api.MapRegionRow
import dev.nightjar.mast.ui.map.basemap.NetworkStatus
import javax.inject.Provider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/**
 * The state of the offline map data for the map screen, from the downloader: the region download
 * status, the region rows, the region of the phone, the old boxes and the connection of the phone. It
 * is event-driven: a new value comes with each status change, each change of the region table, each
 * region change and each connection change. No timer runs.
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
        val hasOldBoxes = downloader.legacyBoxes.boxes()
        if (!downloader.mapRegionsConfigured) {
            // No region host: nothing can download. Old boxes may still draw, so they still count as data.
            emitAll(
                hasOldBoxes.map { boxes ->
                    if (boxes.any { it.readable }) MapDataStatus.Ready else MapDataStatus.Unavailable
                },
            )
            return@flow
        }
        val region = downloader.regionMap
        emitAll(
            combine(
                region.status,
                region.rows(),
                region.currentRegionId,
                hasOldBoxes,
                network.online,
            ) { status, rows, current, boxes, online ->
                mapDataStatusOf(status, rows, current, boxes.any { it.readable }, online)
            },
        )
    }.distinctUntilChanged().flowOn(io)
}

/**
 * The map data state from the region download [status], the region [rows], the [current] region of
 * the phone, whether an old box can still draw ([oldBoxReady]) and the connection [online]. Pure, for tests.
 *
 * - A download that runs names its region with its progress.
 * - A file that does not fit the free storage, or the size limit of region files, reports the storage
 *   that the rest of the file needs.
 * - A list of regions that did not pass its checks is unavailable when the phone holds no map data;
 *   with map data on the phone it stays ready, because the data is intact.
 * - Waiting work, or a region that is not complete yet, is not downloaded; [online] tells whether the
 *   download can start now or waits for a connection.
 * - With no work left, the data is ready when the current region is complete, or, with no current
 *   region, when any region file or old box holds data the map can draw.
 */
internal fun mapDataStatusOf(
    status: RegionStatus,
    rows: List<MapRegionRow>,
    current: String?,
    oldBoxReady: Boolean,
    online: Boolean,
): MapDataStatus {
    val complete = rows.filter { it.state == MapRegionRow.STATE_COMPLETE }
    val anyData = complete.isNotEmpty() || oldBoxReady
    val currentReady = current != null && complete.any { it.id == current }
    return when (status) {
        is RegionStatus.Downloading -> MapDataStatus.Downloading(
            region = status.name.ifBlank { status.regionId },
            percent = percentOf(status.doneBytes, status.totalBytes),
        )

        is RegionStatus.NeedsStorage -> MapDataStatus.NeedsStorage(status.bytes)
        is RegionStatus.OverLimit -> MapDataStatus.NeedsStorage(status.bytes.coerceAtLeast(1))
        RegionStatus.Unavailable -> if (anyData) MapDataStatus.Ready else MapDataStatus.Unavailable
        RegionStatus.Waiting -> if (currentReady) MapDataStatus.Ready else MapDataStatus.NotDownloaded(online)
        RegionStatus.Idle -> when {
            currentReady -> MapDataStatus.Ready
            current != null -> MapDataStatus.NotDownloaded(online)
            anyData -> MapDataStatus.Ready
            else -> MapDataStatus.NotDownloaded(online)
        }
    }
}

/** The progress from 0 to 100. A total of 0 or less reads as 0; a count above the total reads as 100. */
internal fun percentOf(done: Long, total: Long): Int =
    if (total <= 0) 0 else (done.coerceAtLeast(0L) * PERCENT_MAX / total).toInt().coerceIn(0, PERCENT_MAX)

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
