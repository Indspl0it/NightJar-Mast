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
import dev.nightjar.mast.downloader.leak.RunningTileJobs
import dev.nightjar.mast.downloader.leak.SensitiveLeakScanner
import dev.nightjar.mast.downloader.leak.SensitiveValuesProvider
import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.downloader.model.JobKind
import dev.nightjar.mast.downloader.model.JobUrls
import dev.nightjar.mast.downloader.tiles.auto.plan.LocationFix
import dev.nightjar.mast.downloader.tiles.auto.plan.PlaceDecision
import dev.nightjar.mast.downloader.tiles.auto.plan.VisibleArea
import dev.nightjar.mast.downloader.tiles.auto.plan.VisibleDecision
import dev.nightjar.mast.downloader.tiles.auto.work.AutoMapController
import dev.nightjar.mast.downloader.tiles.auto.work.AutoMapScheduler
import dev.nightjar.mast.downloader.tiles.auto.work.AutoMapWorker
import dev.nightjar.mast.downloader.tiles.auto.work.MapPlanResult
import dev.nightjar.mast.downloader.tiles.fetch.TileFetchJob
import dev.nightjar.mast.downloader.tiles.provide.OfflineTileProvider
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.DataPackDao
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.LocationFixRow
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
 *   the [identifiers] and the tile boxes that are downloading now.
 * - [workerFactory] builds the automatic map worker. Add it to the delegating worker factory of the
 *   app. It builds nothing until WorkManager asks for the worker.
 * - [start] keeps the leak values fresh, resumes automatic map boxes that did not finish, and
 *   plans the 50 km circle of each new place from the fixes the recorder already stores. The
 *   recorder drops mock fixes, so these are real fixes. It never asks for a fix.
 * - [planAroundMapFix] and [planVisibleMapArea] are the map screen's own input. The map screen
 *   shows a mock position too, so it plans the map for that position. This input plans tiles only:
 *   nothing else in the app reads it.
 *
 * Every member is built on first use, never in the constructor. A bundled allow-list that cannot be
 * read stops every download: the parts that need it throw, and the workers fail.
 *
 * @param identifiers the identifiers of the phone and its SIMs, for the leak scanner.
 * @param egressGrant opens the egress firewall of the boot module for each download host.
 * @param allowListText reads the allow-list JSON. The app reads the bundled asset.
 * @param log takes one line of text, for example the reason why no map download is planned. It never
 *   gets a position or an identifier.
 */
public class DownloaderGraph(
    private val context: Context,
    private val cells: CellDao,
    private val locations: LocationDao,
    private val packs: DataPackDao,
    private val logs: DownloadLogDao,
    private val identifiers: DeviceIdentifiers,
    private val egressGrant: EgressGrant = EgressGrant.NONE,
    private val allowListText: () -> String = {
        context.assets.open(ALLOW_LIST_ASSET).bufferedReader().use { it.readText() }
    },
    private val log: (String) -> Unit = {},
) {
    /** The tile boxes that are downloading now. The leak scanner allows only their tiles. */
    public val running: RunningTileJobs = RunningTileJobs()

    private val allowList: AllowList by lazy {
        checkNotNull(AllowList.parse(allowListText())) { "The bundled allow-list is not valid." }
    }

    private val sensitive: SensitiveValuesProvider by lazy { SensitiveValuesProvider(cells, locations, identifiers) }

    /** The one HTTP client of the app. It stays inside this module. */
    internal val client: OkHttpClient by lazy {
        val auditor = RequestAuditor(
            allowList = allowList,
            log = RequestLog(logs),
            extraScanners = listOf(SensitiveLeakScanner(sensitive, running, allowList)),
            sensitiveValues = sensitive,
        )
        AuditedHttpClient.create(auditor, egressGrant)
    }

    /**
     * The hosts that a map batch connects to: the tile host of the allow-list. A batch begins and
     * ends with the same set, because the allow-list does not change while the process runs.
     */
    private val tileHosts: Set<String> by lazy { batchHosts(allowList, JobKind.TileBox) }

    private val tilesDir: File by lazy { File(context.noBackupFilesDir, TILES_DIR).apply { mkdirs() } }

    private val fetchJob: TileFetchJob by lazy {
        TileFetchJob(client = client, urls = JobUrls(allowList), dao = packs, tilesDir = tilesDir, running = running)
    }

    /** The offline map tiles. The map takes its tiles from here only. */
    public val tiles: OfflineTileProvider by lazy { OfflineTileProvider(packs, tilesDir) }

    private val autoScheduler: AutoMapScheduler by lazy { AutoMapScheduler(WorkManager.getInstance(context)) }

    /** The automatic map downloads. */
    public val autoMap: AutoMapController by lazy {
        AutoMapController(
            dao = packs,
            fetchJob = fetchJob,
            provider = tiles,
            enqueuer = autoScheduler,
            // The batch holds the tile host on the grants. The firewall exception ends when the
            // last batch that holds a host ends, not at its time limit, and a batch that ends never
            // cuts another batch that is still downloading.
            onBatchStart = { egressGrant.begin(tileHosts) },
            onBatchEnd = { withContext(Dispatchers.IO) { egressGrant.close(tileHosts) } },
        )
    }

    /** Builds [AutoMapWorker]; null for every other worker. */
    public val workerFactory: WorkerFactory = object : WorkerFactory() {
        override fun createWorker(
            appContext: Context,
            workerClassName: String,
            workerParameters: WorkerParameters,
        ): ListenableWorker? = when (workerClassName) {
            AutoMapWorker::class.java.name -> AutoMapWorker(appContext, workerParameters, autoMap)
            else -> null
        }
    }

    /**
     * True when the allow-list names a map tile host, so map data can download. The allow-list is
     * bundled and read once, so the value does not change while the app runs.
     */
    public val mapTilesConfigured: Boolean get() = tileHostSet(allowList)

    /**
     * Plans the 50 km circle around the position that the map screen shows, when no stored or
     * planned area holds it. [accuracyMetres] is null when the position has no accuracy, as a mock
     * position often has; the position is on screen, so it counts as exact. This is one try for one
     * event: a failure waits for the next new place, not for a timer.
     */
    public suspend fun planAroundMapFix(lat: Double, lon: Double, accuracyMetres: Double?): MapPlanResult {
        if (!tileHostSet(allowList)) return MapPlanResult.HostNotSet
        return when (autoMap.onFix(LocationFix(lat, lon, accuracyMetres ?: 0.0))) {
            is PlaceDecision.Fetch -> MapPlanResult.Queued
            PlaceDecision.Covered -> MapPlanResult.Covered
            PlaceDecision.Ignored -> MapPlanResult.Ignored
        }
    }

    /**
     * Plans the tiles of the area that the map screen shows, when no stored or planned area holds
     * some part of it. [zoom] is the zoom of the tiles that the map draws. Call it once for each
     * camera-settle event. This is one try for one event: there is no retry.
     */
    public suspend fun planVisibleMapArea(
        south: Double,
        west: Double,
        north: Double,
        east: Double,
        zoom: Int,
    ): MapPlanResult {
        if (!tileHostSet(allowList)) return MapPlanResult.HostNotSet
        return when (autoMap.onVisibleArea(VisibleArea(south, west, north, east, zoom))) {
            is VisibleDecision.Fetch -> MapPlanResult.Queued
            VisibleDecision.Covered -> MapPlanResult.Covered
            VisibleDecision.Ignored -> MapPlanResult.Ignored
        }
    }

    /** Starts the leak values, the resume of unfinished boxes and the fix feed in [scope]. */
    public fun start(scope: CoroutineScope): Job = scope.launch {
        // A new fix means a new place: the sensitive values change. The fix itself never goes on.
        sensitive.start(this, locations.observeLatestFix().map { })
        try {
            autoScheduler.enqueue()
        } catch (e: RuntimeException) {
            // WorkManager is not ready. The next new place queues the work again.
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
                // No allowed tile host (none, or a reserved placeholder): a planned box could never
                // be fetched and would only wake the worker and retry. Plan nothing, say why once.
                if (!tileHostSet(allowList)) {
                    if (!hostLogged) {
                        hostLogged = true
                        log(NO_TILE_HOST_REASON)
                    }
                    continue
                }
                autoMap.onFix(fixOf(row))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // One fix that fails to plan never stops the feed. The next fix tries again.
            }
        }
    }

    public companion object {
        /**
         * True when [allowList] names a real map tile host. A missing host or a host under the
         * reserved `.invalid` top-level domain is a placeholder: no host is chosen yet.
         */
        internal fun tileHostSet(allowList: AllowList): Boolean {
            val host = allowList.hostFor(JobKind.TileBox)?.host?.trim()?.trimEnd('.')?.lowercase() ?: return false
            return host.isNotEmpty() && host != "invalid" && !host.endsWith(".invalid")
        }

        /** The allow-list host of [kind] in the form the grants count it, or an empty set when there is none. */
        internal fun batchHosts(allowList: AllowList, kind: JobKind): Set<String> =
            setOfNotNull(allowList.hostFor(kind)?.host?.trim()?.trimEnd('.')?.lowercase()?.takeIf(String::isNotEmpty))

        /** The worker class names that [workerFactory] builds. */
        public val WORKER_CLASS_NAMES: Set<String> = setOf(AutoMapWorker::class.java.name)

        /** Why the automatic map download plans nothing while the allow-list names no tile host. */
        internal const val NO_TILE_HOST_REASON: String =
            "The map download plans no area: the allow-list names no map tile host."

        internal const val ALLOW_LIST_ASSET: String = "allowlist.json"
        internal const val TILES_DIR: String = "map-tiles"

        /** The planner input of a stored fix. A fix without an accuracy counts as unknown, so it is ignored. */
        private fun fixOf(row: LocationFixRow): LocationFix =
            LocationFix(lat = row.lat, lon = row.lon, accuracyMeters = row.accM ?: Double.POSITIVE_INFINITY)
    }
}
