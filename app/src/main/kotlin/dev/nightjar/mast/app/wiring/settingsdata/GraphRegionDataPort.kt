package dev.nightjar.mast.app.wiring.settingsdata

import dev.nightjar.mast.downloader.DownloaderGraph
import dev.nightjar.mast.downloader.legacy.LegacyBox
import dev.nightjar.mast.downloader.regions.RegionManifest
import dev.nightjar.mast.downloader.regions.RegionPlanResult
import dev.nightjar.mast.downloader.regions.RegionStatus
import dev.nightjar.mast.store.api.MapRegionRow
import javax.inject.Provider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * The downloader graph as a [RegionDataPort]. The graph is built on the first collect or call, never
 * when the sheet is injected.
 */
internal class GraphRegionDataPort(private val graph: Provider<DownloaderGraph>) : RegionDataPort {

    override fun rows(): Flow<List<MapRegionRow>> = flow { emitAll(graph.get().regionMap.rows()) }

    override val status: Flow<RegionStatus> = flow { emitAll(graph.get().regionMap.status) }

    override val manifest: Flow<RegionManifest?> = flow { emitAll(graph.get().regionMap.manifest) }

    override fun oldBoxes(): Flow<List<LegacyBox>> = flow { emitAll(graph.get().legacyBoxes.boxes()) }

    override suspend fun addRegion(id: String): RegionPlanResult = graph.get().regionMap.addRegion(id)

    override suspend fun downloadAgain(id: String): RegionPlanResult = graph.get().regionMap.downloadAgain(id)

    override suspend fun removeRegion(id: String) {
        graph.get().regionMap.removeRegion(id)
    }

    override suspend fun removeOldBox(id: Long): Boolean = graph.get().legacyBoxes.delete(id)
}
