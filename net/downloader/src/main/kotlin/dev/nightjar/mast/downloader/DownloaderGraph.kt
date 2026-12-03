package dev.nightjar.mast.downloader

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import dev.nightjar.mast.downloader.audit.AuditedHttpClient
import dev.nightjar.mast.downloader.audit.RequestAuditor
import dev.nightjar.mast.downloader.audit.RequestLog
import dev.nightjar.mast.downloader.http.EgressGrant
import dev.nightjar.mast.downloader.leak.DeviceIdentifiers
import dev.nightjar.mast.downloader.leak.RunningRegionJobs
import dev.nightjar.mast.downloader.leak.SensitiveLeakScanner
import dev.nightjar.mast.downloader.leak.SensitiveValuesProvider
import dev.nightjar.mast.downloader.legacy.LegacyTileBoxes
import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.downloader.model.JobKind
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.regions.RegionFileDownload
import dev.nightjar.mast.downloader.regions.RegionFiles
import dev.nightjar.mast.downloader.regions.RegionManifest
import dev.nightjar.mast.downloader.regions.RegionManifestFetch
import dev.nightjar.mast.downloader.regions.RegionMapController
import dev.nightjar.mast.downloader.regions.RegionMapScheduler
import dev.nightjar.mast.downloader.regions.RegionMapWorker
import dev.nightjar.mast.downloader.regions.RegionPlanResult
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.DataPackDao
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.MapRegionDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/**
 * Builds the downloader for the app, so that the app module needs no HTTP or DataStore types.
 *
 * - [client] is the one HTTP client of the app. Every request goes through the request auditor:
 *   the allow-list, the header policy, and the leak scanner over the recent cells, the recent fixes,
 *   the [identifiers] and the region files that download now.
 * - [workerFactory] builds the region worker. Add it to the delegating worker factory of the app. It
 *   builds nothing until WorkManager asks for the worker.
 * - [start] keeps the leak values fresh, loads the stored manifest, queues the pending downloads,
 *   and gives the region controller each fix that the recorder already stores. The recorder drops
 *   mock fixes, so these are real fixes. It never asks for a fix.
 * - [planAroundMapFix] is the map screen's own input. The map screen shows a mock position too, so it
 *   plans the region for that position. This input plans regions only: nothing else in the app reads it.
 *
 * Every member is built on first use, never in the constructor. A bundled allow-list that cannot be
 * read stops every download: the parts that need it throw, and the workers fail.
 *
 * @param identifiers the identifiers of the phone and its SIMs, for the leak scanner.
 * @param egressGrant opens the egress firewall of the boot module for each download host.
 * @param allowListText reads the allow-list JSON. The app reads the bundled asset.
 * @param manifestKeyText reads the public key of the manifest signature, as base64 text. The app reads the
 *   bundled asset. A key that is missing or not valid makes every manifest fail its check.
 * @param log takes one line of text, for example the reason why no map download is planned. It never
 *   gets a position or an identifier.
 */
public class DownloaderGraph(
    private val context: Context,
    private val cells: CellDao,
    private val locations: LocationDao,
    private val packs: DataPackDao,
    private val regions: MapRegionDao,
    private val logs: DownloadLogDao,
    private val identifiers: DeviceIdentifiers,
    private val egressGrant: EgressGrant = EgressGrant.NONE,
    private val allowListText: () -> String = {
        context.assets.open(ALLOW_LIST_ASSET).bufferedReader().use { it.readText() }
    },
    private val manifestKeyText: () -> String = {
        context.assets.open(MANIFEST_KEY_ASSET).bufferedReader().use { it.readText() }
    },
    private val log: (String) -> Unit = {},
) {
    /** The region files that download now. The leak scanner allows only their requests. */
    public val running: RunningRegionJobs = RunningRegionJobs()

    private val allowList: AllowList by lazy {
        checkNotNull(AllowList.parse(allowListText())) { "The bundled allow-list is not valid." }
    }

    private val sensitive: SensitiveValuesProvider by lazy { SensitiveValuesProvider(cells, locations, identifiers) }

    private val requestLog: RequestLog by lazy { RequestLog(logs) }

    /** The one HTTP client of the app. It stays inside this module. */
    internal val client: OkHttpClient by lazy {
        val auditor = RequestAuditor(
            allowList = allowList,
            log = requestLog,
            extraScanners = listOf(SensitiveLeakScanner(sensitive, running, allowList)),
            sensitiveValues = sensitive,
        )
        AuditedHttpClient.create(auditor, egressGrant)
    }

    /**
     * The hosts that a run connects to: the manifest host and the region file host of the allow-list.
     * A run begins and ends with the same set, because the allow-list does not change while the process runs.
     */
    private val mapHosts: Set<String> by lazy {
        batchHosts(allowList, JobKind.Manifest) + batchHosts(allowList, JobKind.RegionFile)
    }

    private val regionFiles: RegionFiles by lazy {
        RegionFiles(File(context.noBackupFilesDir, REGIONS_DIR).apply { mkdirs() })
    }

    private val tilesDir: File by lazy { File(context.noBackupFilesDir, TILES_DIR) }

    /** The boxes that earlier versions downloaded. The map reads them until a complete region covers them. */
    public val legacyBoxes: LegacyTileBoxes by lazy { LegacyTileBoxes(packs, tilesDir) }

    private val scheduler: RegionMapScheduler by lazy { RegionMapScheduler(WorkManager.getInstance(context)) }

    private val manifestFetch: RegionManifestFetch by lazy {
        RegionManifestFetch(
            client = client,
            urls = JobUrls(allowList),
            files = regionFiles,
            key = RegionManifest.publicKey(try { manifestKeyText() } catch (e: java.io.IOException) { "" }),
            flushLog = { requestLog.flush() },
        )
    }

    private val fileDownload: RegionFileDownload by lazy {
        RegionFileDownload(
            client = client,
            urls = JobUrls(allowList),
            store = regions,
            files = regionFiles,
            running = running,
            flushLog = { requestLog.flush() },
        )
    }

    /** The map region downloads and the region files. */
    public val regionMap: RegionMapController by lazy {
        RegionMapController(
            store = regions,
            files = regionFiles,
            manifests = manifestFetch,
            downloads = fileDownload,
            enqueuer = scheduler,
            legacy = legacyBoxes,
            hostSet = { regionHostSet(allowList) },
            isDownloading = running::isRunning,
            // The run holds the map hosts on the grants. The firewall exception ends when the last run
            // that holds a host ends, not at its time limit, and a run that ends never cuts another
            // run that is still downloading.
            onRunStart = { egressGrant.begin(mapHosts) },
            onRunEnd = { withContext(Dispatchers.IO) { egressGrant.close(mapHosts) } },
            log = log,
        )
    }

    /** Builds [RegionMapWorker]; null for every other worker. */
    public val workerFactory: WorkerFactory = object : WorkerFactory() {
        override fun createWorker(
            appContext: Context,
            workerClassName: String,
            workerParameters: WorkerParameters,
        ): ListenableWorker? = when (workerClassName) {
            RegionMapWorker::class.java.name -> RegionMapWorker(appContext, workerParameters, regionMap)
            else -> null
        }
    }

    /**
     * True when the allow-list names a map region host, so map data can download. The allow-list is
     * bundled and read once, so the value does not change while the app runs.
     */
    public val mapRegionsConfigured: Boolean get() = regionHostSet(allowList)

    /**
     * Plans the region that holds the position that the map screen shows. A position with no accuracy
     * (null) counts as unknown, like a stored fix with none, so it is ignored. This is one try for one
     * event: a failure waits for the next event, not for a timer.
     */
    public suspend fun planAroundMapFix(lat: Double, lon: Double, accuracyMetres: Double?): RegionPlanResult =
        regionMap.onFix(lat, lon, accuracyMetres ?: UNKNOWN_ACCURACY)

    /** Starts the leak values, the stored manifest, the pending downloads and the fix feed in [scope]. */
    public fun start(scope: CoroutineScope): Job = scope.launch {
        // A new fix means a new place: the sensitive values change. The fix itself never goes on.
        sensitive.start(this, locations.observeLatestFix().map { })
        try {
            regionMap.onAppStart()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // WorkManager is not ready, or a file could not be read. The next fix queues the work again.
        }
        // A loop over a channel, not a collector lambda: the module then has no class whose
        // method takes a stored fix, so no caller can hand the downloader a location row.
        var hostLogged = false
        val fixes = locations.observeLatestFix()
            .filterNotNull()
            .distinctUntilChangedBy { it.id }
            .produceIn(this)
        for (row in fixes) {
            try {
                // No allowed region host (none, or a reserved placeholder): a planned row could never
                // be fetched and would only wake the worker. Plan nothing, say why once.
                if (!regionHostSet(allowList)) {
                    if (!hostLogged) {
                        hostLogged = true
                        log(NO_REGION_HOST_REASON)
                    }
                    continue
                }
                regionMap.onFix(row.lat, row.lon, accuracyOf(row))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // One fix that fails to plan never stops the feed. The next fix tries again.
            }
        }
    }

    public companion object {
        /**
         * True when [allowList] names a real map region host. A missing host or a host under the
         * reserved `.invalid` top-level domain is a placeholder: the owner has not chosen one.
         */
        internal fun regionHostSet(allowList: AllowList): Boolean {
            val host = allowList.hostFor(JobKind.RegionFile)?.host?.trim()?.trimEnd('.')?.lowercase() ?: return false
            return host.isNotEmpty() && host != "invalid" && !host.endsWith(".invalid")
        }

        /** The allow-list host of [kind] in the form the grants count it, or an empty set when there is none. */
        internal fun batchHosts(allowList: AllowList, kind: JobKind): Set<String> =
            setOfNotNull(allowList.hostFor(kind)?.host?.trim()?.trimEnd('.')?.lowercase()?.takeIf(String::isNotEmpty))

        /** The worker class names that [workerFactory] builds. */
        public val WORKER_CLASS_NAMES: Set<String> = setOf(RegionMapWorker::class.java.name)

        /** Why the region download plans nothing while the allow-list names no region host. */
        internal const val NO_REGION_HOST_REASON: String =
            "The map download plans no region: the allow-list names no map region host."

        internal const val ALLOW_LIST_ASSET: String = "allowlist.json"
        internal const val MANIFEST_KEY_ASSET: String = "regions/manifest_key.txt"
        internal const val REGIONS_DIR: String = "map-regions"
        internal const val TILES_DIR: String = "map-tiles"

        /** The accuracy of a position that has none. It counts as unknown, so the position is ignored. */
        private const val UNKNOWN_ACCURACY: Double = Double.POSITIVE_INFINITY

        /** The accuracy of a stored fix. A fix without an accuracy counts as unknown, so it is ignored. */
        private fun accuracyOf(row: LocationFixRow): Double = row.accM ?: UNKNOWN_ACCURACY
    }
}
