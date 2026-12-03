package dev.nightjar.mast.app.wiring.downloader

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.downloader.DownloaderGraph
import dev.nightjar.mast.downloader.leak.DeviceIdentifierValues
import dev.nightjar.mast.downloader.leak.DeviceIdentifiers
import dev.nightjar.mast.downloader.legacy.LegacyTileBoxes
import dev.nightjar.mast.downloader.regions.RegionMapController
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.DataPackDao
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.MapRegionDao
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/**
 * Wires the downloader: the one audited HTTP client, the map region downloads from the fixes the
 * recorder stores, the region files and the download workers.
 *
 * The app module never sees an HTTP client: [DownloaderGraph] owns it, and every request goes
 * through the request auditor.
 */
@Module
@InstallIn(SingletonComponent::class)
object DownloaderWiringModule {

    @Provides
    @Singleton
    fun downloaderGraph(
        @ApplicationContext context: Context,
        cells: CellDao,
        locations: LocationDao,
        packs: DataPackDao,
        regions: MapRegionDao,
        logs: DownloadLogDao,
        bridge: Provider<BridgeRequests>,
    ): DownloaderGraph = DownloaderGraph(
        context = context,
        cells = cells,
        locations = locations,
        packs = packs,
        regions = regions,
        logs = logs,
        identifiers = NoPlainIdentifiers,
        // With the boot module, the egress firewall lets the app reach only granted addresses.
        egressGrant = BridgeEgressGrant({ bridge.get() }),
        log = { NjLog.i("Downloader", it) },
    )

    /** The map region downloads and region files, for the map screen and Settings. */
    @Provides
    fun regionMap(graph: DownloaderGraph): RegionMapController = graph.regionMap

    /** The boxes that earlier versions downloaded, until a complete region file covers them. */
    @Provides
    fun legacyBoxes(graph: DownloaderGraph): LegacyTileBoxes = graph.legacyBoxes

    /**
     * The download workers, for the delegating worker factory of the app. The graph is built only
     * when WorkManager asks for one of its workers, never when the application is injected.
     */
    @Provides
    @IntoSet
    fun downloaderWorkers(graph: Provider<DownloaderGraph>): WorkerFactory =
        NamedWorkerFactory(DownloaderGraph.WORKER_CLASS_NAMES) { graph.get().workerFactory }

    @Provides
    @IntoSet
    fun downloaderStartTask(
        graph: Provider<DownloaderGraph>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "downloader"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            graph.get().start(scope)
        }
    }
}

/**
 * The app keeps no plain subscriber, device or SIM identifier: the store holds keyed hashes only, so
 * no identifier from app state can reach a request. The leak scanner still checks recent cells,
 * recent fixes and the identifier shapes, and a region file request holds only the region and build of an active job.
 */
internal object NoPlainIdentifiers : DeviceIdentifiers {
    override suspend fun current(): DeviceIdentifierValues = DeviceIdentifierValues.NONE
}

/**
 * A worker factory that builds its [delegate] only for the worker classes in [names]. For every
 * other worker it returns null and builds nothing.
 */
internal class NamedWorkerFactory(
    private val names: Set<String>,
    private val delegate: () -> WorkerFactory,
) : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? =
        if (workerClassName in names) delegate().createWorker(appContext, workerClassName, workerParameters) else null
}
