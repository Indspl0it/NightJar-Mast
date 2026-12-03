package dev.nightjar.mast.downloader.regions

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.downloader.legacy.LegacyTileBoxes
import dev.nightjar.mast.store.api.MapRegionDao
import dev.nightjar.mast.store.api.MapRegionRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Queues the region download work. WorkManager does it in the app; tests record the calls. */
public fun interface WorkEnqueuer {
    public fun enqueue()
}

/** What the map shows about the region downloads. */
public sealed interface RegionStatus {
    /** No download waits or runs. */
    public data object Idle : RegionStatus

    /** A region file downloads. [doneBytes] and [totalBytes] count the file. */
    public data class Downloading(
        val regionId: String,
        val name: String,
        val doneBytes: Long,
        val totalBytes: Long,
    ) : RegionStatus

    /** A download waits: no connection, a stop of the work, or a failure. The next event runs it again. */
    public data object Waiting : RegionStatus

    /** No map region host is set, or the manifest did not pass its checks. No region can download. */
    public data object Unavailable : RegionStatus

    /**
     * The phone has too little free storage for the file.
     *
     * @property bytes An upper estimate of the storage that the rest of the file needs, more than 0.
     */
    public data class NeedsStorage(val bytes: Long) : RegionStatus {
        init {
            require(bytes > 0) { "A storage need is more than 0 bytes: $bytes" }
        }
    }

    /** The region files on the phone use the size limit, and every file is the current region or one that the user added. */
    public data class OverLimit(val bytes: Long) : RegionStatus
}

/** The answer of the controller to a position or to a user choice. */
public enum class RegionPlanResult {
    /** A download is queued for the region. */
    Queued,

    /** The complete file of the current build is on the phone. Nothing was queued. */
    Covered,

    /** The position cannot name a region: no usable position, or an accuracy above 2 km. */
    Ignored,

    /** No region outline holds the position or lies within 25 km of it. */
    NoRegion,

    /** No map region host is set (a placeholder host). Nothing can download. */
    HostNotSet,

    /** The last download of this build did not match its hash. [RegionMapController.downloadAgain] or a new build replaces it. */
    FailedCheck,
}

/** The end of [RegionMapController.runPending]. */
public enum class RegionRunOutcome {
    /** Nothing is left to download. */
    Done,

    /** A download stopped early. The rows stay pending and the next event runs them. There is no retry. */
    Stopped,
}

/**
 * Decides which map region files the phone holds, and downloads them. It replaces the tile
 * planners: the phone downloads whole region files, never single tiles.
 *
 * Events (one try each, no timer, no retry loop):
 * - a position ([onFix]), which also covers "a region is entered";
 * - the start of the app ([onAppStart]);
 * - a choice of the user ([addRegion], [removeRegion]).
 *
 * Each event only writes rows and queues the work; the worker runs [runPending]. A failed run ends
 * with the rows still pending. The next event runs them.
 *
 * Rules:
 * - One GET of the manifest at the start of a run (conditional, so most runs get 304).
 * - A file needs free storage of its size plus a tenth. The size limit of all region files is
 *   [capBytes]; when a new file does not fit, the oldest regions that are not the current region and
 *   that the user did not add are removed first.
 * - An older build is deleted only after the newer build is complete and its hash matched.
 * - A box that an earlier version downloaded is deleted in the same event in which a complete region
 *   covers it.
 */
public class RegionMapController(
    private val store: MapRegionDao,
    private val files: RegionFiles,
    private val manifests: RegionManifestFetch,
    private val downloads: RegionFileDownload,
    private val enqueuer: WorkEnqueuer,
    private val legacy: LegacyTileBoxes? = null,
    private val hostSet: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    private val capBytes: Long = DEFAULT_CAP_BYTES,
    /** True while a download of the region [String] and build [String] runs. [reconcile] leaves its files alone. */
    private val isDownloading: (String, String) -> Boolean = { _, _ -> false },
    /** Called when a run starts, for example to open the firewall for the host. */
    private val onRunStart: () -> Unit = {},
    /** Called when a run ends, also after a cancel. */
    private val onRunEnd: suspend () -> Unit = {},
    private val log: (String) -> Unit = { NjLog.i(TAG, it) },
) {
    private val statusState = MutableStateFlow<RegionStatus>(RegionStatus.Idle)
    private val manifestState = MutableStateFlow<RegionManifest?>(null)
    private val currentState = MutableStateFlow<String?>(null)

    @Volatile
    private var lastFix: RegionFix? = null

    /** What the map shows about the downloads. */
    public val status: StateFlow<RegionStatus> = statusState.asStateFlow()

    /** The verified manifest, or null while the phone has none. The list of regions that the user can add. */
    public val manifest: StateFlow<RegionManifest?> = manifestState.asStateFlow()

    /** The id of the region that holds the last usable position, or null. */
    public val currentRegionId: StateFlow<String?> = currentState.asStateFlow()

    /** Every region row. Emits again on each change. */
    public fun rows(): Flow<List<MapRegionRow>> = store.observeAll()

    /** The complete region files that exist on the phone, oldest region first. */
    public fun completeFiles(rows: List<MapRegionRow>): List<RegionFileRef> = rows
        .filter { it.state == MapRegionRow.STATE_COMPLETE }
        .mapNotNull { row -> files.file(row.id, row.build)?.takeIf { it.isFile }?.let { RegionFileRef(row.id, row.build, it) } }
        .sortedWith(compareBy({ it.regionId }, { it.build }))

    /** Records that the map showed [regionId] now. The size limit removes the least recently shown region first. */
    public suspend fun markUsed(regionId: String) {
        store.markUsed(regionId, clock())
    }

    /**
     * The app started. Loads the stored manifest and queues the work: one conditional GET of the
     * manifest, and the downloads that are still pending.
     */
    public suspend fun onAppStart() {
        loadStoredManifest()
        reconcile()
        if (hostSet()) enqueuer.enqueue()
    }

    /**
     * One usable position. Finds the region offline, adds a pending row for it when the phone has no
     * complete file of the current build, and queues the work.
     */
    public suspend fun onFix(lat: Double, lon: Double, accuracyMetres: Double): RegionPlanResult {
        val fix = RegionFix(lat, lon, accuracyMetres)
        if (!hostSet()) return RegionPlanResult.HostNotSet
        val manifest = manifestState.value ?: loadStoredManifest()
        if (manifest == null) {
            // No manifest yet. Keep the position in memory, and let the run fetch the manifest first.
            if (RegionLocator.isUsable(fix)) {
                lastFix = fix
                enqueuer.enqueue()
                return RegionPlanResult.Queued
            }
            return RegionPlanResult.Ignored
        }
        return plan(manifest, fix)
    }

    /** The user adds a region of the manifest. It is kept: the size limit never removes it. */
    public suspend fun addRegion(regionId: String): RegionPlanResult {
        if (!hostSet()) return RegionPlanResult.HostNotSet
        val manifest = manifestState.value ?: loadStoredManifest()
        val region = manifest?.region(regionId)
        if (region == null) {
            // No manifest, or the manifest does not list the region. The run fetches the manifest.
            enqueuer.enqueue()
            return RegionPlanResult.NoRegion
        }
        val result = ensureRow(region, pinned = true)
        return result
    }

    /**
     * The user asks to download region [regionId] again after a file failed its hash check. Every
     * failed build of the region goes back to pending with no partial file, and the work is queued.
     * Returns [RegionPlanResult.NoRegion] when the region has no failed build.
     */
    public suspend fun downloadAgain(regionId: String): RegionPlanResult {
        if (!hostSet()) return RegionPlanResult.HostNotSet
        val failed = store.all().filter { it.id == regionId && it.state == MapRegionRow.STATE_CORRUPT }
        if (failed.isEmpty()) return RegionPlanResult.NoRegion
        for (row in failed) {
            files.delete(row.id, row.build)
            store.updateProgress(row.id, row.build, 0L, null)
            store.setState(row.id, row.build, MapRegionRow.STATE_PENDING)
        }
        enqueuer.enqueue()
        return RegionPlanResult.Queued
    }

    /** The user removes a region: every build, its files and its rows. A running download of it ends at its next save. */
    public suspend fun removeRegion(regionId: String) {
        val removed = store.delete(regionId)
        removed.forEach { files.delete(it.id, it.build) }
        if (currentState.value == regionId) currentState.value = null
    }

    /**
     * Runs the pending downloads. The worker calls it. It returns [RegionRunOutcome.Stopped] when a
     * download stops early; nothing retries it.
     */
    public suspend fun runPending(): RegionRunOutcome {
        onRunStart()
        try {
            if (!hostSet()) {
                statusState.value = RegionStatus.Unavailable
                return RegionRunOutcome.Done
            }
            statusState.value = RegionStatus.Idle
            reconcile()
            val manifest = refreshManifest()
            if (manifest != null) {
                planUpdates(manifest)
                lastFix?.let { plan(manifest, it, enqueue = false) }
            }
            return downloadPending(manifest)
        } finally {
            withContext(NonCancellable) { onRunEnd() }
        }
    }

    // ---- planning

    private suspend fun plan(manifest: RegionManifest, fix: RegionFix, enqueue: Boolean = true): RegionPlanResult =
        when (val located = RegionLocator(manifest).locate(fix)) {
            LocatedRegion.Ignored -> RegionPlanResult.Ignored
            LocatedRegion.None -> {
                lastFix = fix
                RegionPlanResult.NoRegion
            }

            is LocatedRegion.Inside -> planRegion(located.region, fix, enqueue)
            is LocatedRegion.Near -> planRegion(located.region, fix, enqueue)
        }

    private suspend fun planRegion(region: ManifestRegion, fix: RegionFix, enqueue: Boolean): RegionPlanResult {
        lastFix = fix
        currentState.value = region.id
        return ensureRow(region, pinned = false, enqueue = enqueue)
    }

    /**
     * Makes sure the phone holds, or will download, the current build of [region]. Never resets the
     * progress of a row that exists: the insert changes nothing when the row is there.
     */
    private suspend fun ensureRow(region: ManifestRegion, pinned: Boolean, enqueue: Boolean = true): RegionPlanResult {
        val rows = store.all().filter { it.id == region.id }
        val sameBuild = rows.firstOrNull { it.build == region.build }
        if (pinned) rows.filter { !it.pinned }.forEach { store.upsert(it.copy(pinned = true)) }
        when {
            sameBuild?.state == MapRegionRow.STATE_COMPLETE -> {
                store.markUsed(region.id, clock())
                if (legacy != null) coverLegacy(manifestState.value)
                return RegionPlanResult.Covered
            }

            sameBuild?.state == MapRegionRow.STATE_CORRUPT -> return RegionPlanResult.FailedCheck
            sameBuild == null -> {
                // A pending row of an older build is replaced: its partial file cannot continue.
                rows.filter { it.state != MapRegionRow.STATE_COMPLETE }.forEach {
                    store.deleteBuild(it.id, it.build)
                    files.delete(it.id, it.build)
                }
                val keep = pinned || rows.any { it.pinned }
                store.insertIfAbsent(newRow(region, keep))
            }
        }
        if (enqueue) enqueuer.enqueue()
        return RegionPlanResult.Queued
    }

    /** A region that has a complete older build gets a pending row for the new build. The old one stays until the new one is complete. */
    private suspend fun planUpdates(manifest: RegionManifest) {
        val rows = store.all()
        for (region in manifest.regions) {
            val mine = rows.filter { it.id == region.id }
            if (mine.none { it.state == MapRegionRow.STATE_COMPLETE }) continue
            if (mine.any { it.build == region.build }) continue
            store.insertIfAbsent(newRow(region, mine.any { it.pinned }))
        }
        // A pending row whose build left the manifest, or that does not match it, can never finish.
        for (row in rows.filter { pending(it) }) {
            val region = manifest.region(row.id)
            if (region == null || region.build != row.build || region.sha256 != row.sha256 || region.bytes != row.bytes) {
                if (store.deleteBuild(row.id, row.build)) files.delete(row.id, row.build)
            }
        }
    }

    private fun newRow(region: ManifestRegion, pinned: Boolean): MapRegionRow = MapRegionRow(
        id = region.id,
        build = region.build,
        name = region.name,
        country = region.country,
        west = region.bounds.west,
        south = region.bounds.south,
        east = region.bounds.east,
        north = region.bounds.north,
        bytes = region.bytes,
        sha256 = region.sha256,
        state = MapRegionRow.STATE_PENDING,
        pinned = pinned,
        createdMs = clock(),
        fileName = "${region.build}.pmtiles",
    )

    // ---- the manifest

    private fun loadStoredManifest(): RegionManifest? {
        val stored = manifests.loadStored()
        if (stored != null) manifestState.value = stored
        return stored
    }

    /** One try to get a newer manifest. Returns the manifest to use: the new one, or the stored one. */
    private suspend fun refreshManifest(): RegionManifest? {
        val stored = manifestState.value ?: loadStoredManifest()
        return when (val result = manifests.fetch(stored)) {
            is ManifestFetchResult.Updated -> {
                manifestState.value = result.manifest
                result.manifest
            }

            ManifestFetchResult.NotModified -> stored
            is ManifestFetchResult.Failed -> {
                log("Manifest not updated: ${result.reason}")
                statusState.value = when (result.reason) {
                    ManifestFetchFailure.Network, ManifestFetchFailure.Server -> RegionStatus.Waiting
                    else -> if (stored == null) RegionStatus.Unavailable else statusState.value
                }
                stored
            }
        }
    }

    // ---- downloads

    private fun pending(row: MapRegionRow): Boolean = row.state == MapRegionRow.STATE_PENDING

    /** The next pending row that this run has not tried, read fresh: a row that an event added during the run counts. */
    private suspend fun nextPending(tried: Set<Pair<String, String>>): MapRegionRow? {
        val current = currentState.value
        return store.all().filter { pending(it) && (it.id to it.build) !in tried }
            .sortedWith(compareByDescending<MapRegionRow> { it.id == current }.thenByDescending { it.pinned }.thenBy { it.id })
            .firstOrNull()
    }

    private suspend fun downloadPending(manifest: RegionManifest?): RegionRunOutcome {
        // One loop over fresh reads: each row is tried once per run, so the loop ends, and a region that an
        // event adds while a file downloads is still in this run. This worker is the only writer of downloads.
        val tried = HashSet<Pair<String, String>>()
        var outcome = RegionRunOutcome.Done
        while (true) {
            val fresh = nextPending(tried) ?: break
            tried += fresh.id to fresh.build
            if (!makeRoom(fresh)) {
                statusState.value = RegionStatus.OverLimit(fresh.bytes)
                outcome = RegionRunOutcome.Stopped
                continue
            }
            statusState.value = RegionStatus.Downloading(fresh.id, fresh.name, fresh.doneBytes, fresh.bytes)
            val result = downloads.download(fresh) { done, total ->
                statusState.value = RegionStatus.Downloading(fresh.id, fresh.name, done, total)
            }
            when (result) {
                is RegionDownloadResult.Complete -> {
                    statusState.value = RegionStatus.Idle
                    coverLegacy(manifest ?: manifestState.value)
                }

                is RegionDownloadResult.NeedsStorage -> {
                    statusState.value = RegionStatus.NeedsStorage(result.bytes.coerceAtLeast(1))
                    return RegionRunOutcome.Stopped
                }

                RegionDownloadResult.Corrupt -> {
                    statusState.value = RegionStatus.Idle
                    log("A region file did not match its hash")
                }

                is RegionDownloadResult.Failed -> {
                    if (result.reason == RegionDownloadFailure.Removed) {
                        statusState.value = RegionStatus.Idle
                    } else {
                        statusState.value = if (result.reason == RegionDownloadFailure.NotAllowed) {
                            RegionStatus.Unavailable
                        } else {
                            RegionStatus.Waiting
                        }
                        log("Region download stopped: ${result.reason}")
                        return RegionRunOutcome.Stopped
                    }
                }
            }
        }
        if (tried.isEmpty()) return if (statusState.value == RegionStatus.Waiting) RegionRunOutcome.Stopped else RegionRunOutcome.Done
        if (outcome == RegionRunOutcome.Done && statusState.value is RegionStatus.Downloading) {
            statusState.value = RegionStatus.Idle
        }
        return outcome
    }

    /**
     * Makes room under the size limit for the file of [row]: removes the complete regions that were
     * shown least recently, never the current region and never a region that the user added. Returns
     * false when the file still does not fit.
     */
    private suspend fun makeRoom(row: MapRegionRow): Boolean {
        val rows = store.all()
        // Another pending file counts with the bytes that it has on the phone now (doneBytes).
        // The file of [row] counts with its full size.
        var used = rows.filter { it.state == MapRegionRow.STATE_COMPLETE }.sumOf { it.bytes }
        val partial = rows.filter { pending(it) && it.id != row.id }.sumOf { it.doneBytes }
        val needs = row.bytes
        if (used + partial + needs <= capBytes) return true
        val current = currentState.value
        // An older build of the region of [row] is deleted after the new one is complete, so it counts too.
        val candidates = rows
            .filter { it.state == MapRegionRow.STATE_COMPLETE && it.id != current && !it.pinned && it.id != row.id }
            .sortedWith(compareBy({ it.lastUsedMs ?: it.createdMs }, { it.id }))
        for (victim in candidates) {
            if (used + partial + needs <= capBytes) break
            if (store.deleteBuild(victim.id, victim.build)) {
                files.delete(victim.id, victim.build)
                used -= victim.bytes
                log("A region file was removed for the size limit")
            }
        }
        return used + partial + needs <= capBytes
    }

    // ---- housekeeping

    /**
     * Makes the rows and the files agree: a complete row without its file is removed so that it plans
     * again; a file without a row, and a partial file of a complete row, is deleted.
     */
    private suspend fun reconcile() {
        val rows = store.all()
        for (row in rows) {
            if (row.state != MapRegionRow.STATE_COMPLETE) continue
            val (size, _) = files.sizes(row.id, row.build)
            if (size != row.bytes) {
                store.deleteBuild(row.id, row.build)
                files.delete(row.id, row.build)
            }
        }
        val known = store.all().associateBy { it.id to it.build }
        for (entry in files.entries()) {
            val row = known[entry.regionId to entry.build]
            // A download that runs holds the final file before its row is complete, and the part file as it grows.
            if (isDownloading(entry.regionId, entry.build)) continue
            val orphan = row == null || (!entry.partial && row.state != MapRegionRow.STATE_COMPLETE) ||
                (entry.partial && row.state == MapRegionRow.STATE_COMPLETE)
            if (orphan) entry.file.delete()
        }
    }

    /** Deletes the legacy boxes that a complete region covers, in the same event. */
    private suspend fun coverLegacy(manifest: RegionManifest?) {
        val legacy = legacy ?: return
        manifest ?: return
        val complete = store.all().filter { it.state == MapRegionRow.STATE_COMPLETE }
            .mapNotNull { manifest.region(it.id) }
        val removed = legacy.deleteCoveredBy(complete)
        if (removed.isNotEmpty()) log("Removed ${removed.size} old map boxes that a region file covers")
    }

    public companion object {
        /** The size limit of all region files: 4 GiB. */
        public const val DEFAULT_CAP_BYTES: Long = 4L * 1024 * 1024 * 1024

        private const val TAG = "NjRegionMap"
    }
}

/** A complete region file on the phone. */
public class RegionFileRef(public val regionId: String, public val build: String, public val file: java.io.File)
