package dev.nightjar.mast.app.debugcontrol

import android.content.Context
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.alerts.route.RouteBackstack
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TowerFilter
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.app.wiring.recorder.StoreServingSampleWriter
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.downloader.DownloaderGraph
import dev.nightjar.mast.downloader.legacy.LegacyTileBoxes
import dev.nightjar.mast.quality.control.ControlJson
import dev.nightjar.mast.recorder.runtime.RecorderController
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.api.TowerDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Optional

/** The stores that the map read of the debug control counts. Debug source set only. */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface MapDebugEntryPoint {
    fun eventDao(): EventDao

    fun sampleDao(): SampleDao

    fun cellDao(): CellDao

    fun towerDao(): TowerDao

    fun locationDao(): LocationDao

    fun towerReader(): Optional<TowerReader>

    fun legacyBoxes(): LegacyTileBoxes

    fun downloadLog(): DownloadLogDao

    fun downloaderGraph(): DownloaderGraph

    fun servingWriter(): StoreServingSampleWriter

    fun recorder(): RecorderController
}

/**
 * Counts what the map screen draws from: the `sims` rows, the serving samples of the last day,
 * the cells and own towers, the stored own fixes, the map boxes and the towers that the reader
 * gives for the last week. It also gives the counters of the serving sample writer (`writer`) and
 * the state of the recorder (`recorder`), so a missing chart shows where the samples stop. Only
 * counts and ages leave the app: no cell key, no position.
 */
internal object MapDebugRead {
    private const val DAY_MS: Long = 24L * 3_600_000L
    private const val WEEK_MS: Long = 7L * DAY_MS
    private const val SLOTS: Int = 2
    private const val RECENT_REQUESTS: Int = 200
    private const val MAX_MESSAGE: Int = 200

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var lastRun: String = "none"

    /** Starts one run of the map region downloads now. [read] shows its outcome as `lastRun`. */
    fun run(context: Context): String {
        val graph = EntryPointAccessors.fromApplication(context.applicationContext, MapDebugEntryPoint::class.java)
        lastRun = "running"
        scope.launch {
            lastRun = try {
                "outcome " + graph.downloaderGraph().regionMap.runPending().name
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                "error " + e.javaClass.simpleName + ": " + e.message.orEmpty().take(MAX_MESSAGE)
            }
        }
        return ControlJson.obj("ok" to true, "started" to true)
    }

    /**
     * Opens the tower screen of the first tower that the reader gives for the last week, placed
     * towers first. The cell key never leaves the app. Use it while NightJar is on the screen.
     */
    suspend fun openTower(context: Context, nowMs: Long): String {
        val graph = EntryPointAccessors.fromApplication(context.applicationContext, MapDebugEntryPoint::class.java)
        val reader = graph.towerReader().orElse(null) ?: return ControlJson.obj("ok" to false, "error" to "no reader")
        val towers = reader.towers(TowerFilter.ALL, TimeSpan((nowMs - WEEK_MS).coerceAtLeast(0L), nowMs)).first()
        val tower = towers.firstOrNull { it.lat != null && it.lon != null } ?: towers.firstOrNull()
            ?: return ControlJson.obj("ok" to false, "error" to "no tower")
        context.startActivity(RouteIntents.open(context, Route.Tower(tower.tower.cellKey), RouteBackstack.NONE))
        return ControlJson.obj("ok" to true, "placed" to (tower.lat != null && tower.lon != null), "towers" to towers.size)
    }

    suspend fun read(context: Context, nowMs: Long): String {
        val graph = EntryPointAccessors.fromApplication(context.applicationContext, MapDebugEntryPoint::class.java)
        val dayAgo = (nowMs - DAY_MS).coerceAtLeast(0L)
        val sims = graph.eventDao().observeSims().first()
        val perSim = (0 until SLOTS).map { slot ->
            val simId = graph.eventDao().simIdForSlot(SimSlot(slot), nowMs)
            val samples = if (simId == null) emptyList() else graph.sampleDao().samples(simId, dayAgo, nowMs)
            mapOf(
                "slot" to slot,
                "simId" to (simId != null),
                "samples" to samples.size,
                "withKey" to samples.count { it.cellKey != null },
                "keys" to samples.mapNotNull { it.cellKey }.toSet().size,
                "lastAgeS" to samples.maxOfOrNull { it.tsMs }?.let { (nowMs - it) / 1_000L },
            )
        }
        val cells = graph.cellDao().cellsSeenSince(dayAgo)
        val towers = graph.towerDao().inBox(-90.0, -180.0, 90.0, 180.0)
        val fixes = graph.locationDao().fixes(dayAgo, nowMs)
        val latest = graph.locationDao().latestFix()
        val boxes = graph.legacyBoxes().boxes().first()
        val regions = graph.downloaderGraph().regionMap.rows().first()
        val requests = graph.downloadLog().observeRecent(RECENT_REQUESTS).first()
        val reader = graph.towerReader().orElse(null)
        val mapTowers = reader?.towers(TowerFilter.ALL, TimeSpan((nowMs - WEEK_MS).coerceAtLeast(0L), nowMs))?.first()
        return ControlJson.obj(
            "ok" to true,
            "simRows" to sims.size,
            "simSlots" to sims.mapNotNull { it.slot },
            "sims" to perSim,
            "writer" to mapOf(
                "withoutSimRow" to graph.servingWriter().withoutSimRow,
                "unknownNetType" to graph.servingWriter().unknownNetType,
                "droppedCount" to graph.servingWriter().droppedCount,
            ),
            "recorder" to mapOf(
                "running" to graph.recorder().running.value,
                "componentFailures" to graph.recorder().componentFailures,
                "heartbeatFailures" to graph.recorder().heartbeatFailures,
                "gapFailures" to graph.recorder().gapFailures,
                "settingFailures" to graph.recorder().settingFailures,
            ),
            "cellsDay" to cells.size,
            "cellsWithGlobalId" to cells.count { it.mcc != null && it.cid != null },
            "cellsPlaced" to cells.count { it.approxLat != null && it.approxLon != null },
            "towersPlaced" to towers.size,
            "fixesDay" to fixes.size,
            "fixProviders" to fixes.groupingBy { it.provider }.eachCount(),
            "latestFixAgeS" to latest?.let { (nowMs - it.tsMs) / 1_000L },
            "boxes" to boxes.size,
            "boxesReadable" to boxes.count { it.readable },
            "boxStates" to boxes.map { "z${it.minZoom}-${it.maxZoom} ${it.sizeBytes}" },
            "regions" to regions.size,
            "regionsComplete" to regions.count { it.state == "complete" },
            "regionStates" to regions.map { "${it.id} ${it.build} ${it.state} ${it.doneBytes}/${it.bytes}" },
            "requests" to requests.size,
            "requestStatus" to requests.groupingBy { it.status?.toString() ?: (it.blockedReason ?: "none") }.eachCount(),
            "lastRun" to lastRun,
            "regionStatus" to graph.downloaderGraph().regionMap.status.value.toString(),
            "reader" to (reader != null),
            "mapTowers" to mapTowers?.size,
            "mapTowersPlaced" to mapTowers?.count { it.lat != null && it.lon != null },
        )
    }
}
