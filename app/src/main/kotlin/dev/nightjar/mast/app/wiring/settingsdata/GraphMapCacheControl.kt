package dev.nightjar.mast.app.wiring.settingsdata

import dev.nightjar.mast.downloader.DownloaderGraph
import dev.nightjar.mast.ui.settings.data.MapCacheControl
import dev.nightjar.mast.ui.settings.data.MapClearResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Clears the map data of the "Map data" sheet through the downloader: it stops the download that
 * runs and removes every stored map region with its file. The graph is built on first use. The file
 * removal runs on [io], never on the main thread.
 */
class GraphMapCacheControl(
    private val graph: () -> DownloaderGraph,
    private val io: CoroutineDispatcher,
) : MapCacheControl {
    override suspend fun clear(): MapClearResult = withContext(io) {
        val outcome = graph().clearMapData()
        if (outcome.failed == 0) MapClearResult.Done else MapClearResult.Partial(outcome.failed)
    }
}
