package dev.nightjar.mast.downloader.tiles.auto.work

import dev.nightjar.mast.downloader.tiles.auto.plan.CoverageIndex
import dev.nightjar.mast.downloader.tiles.auto.plan.GpsAreaPlanner
import dev.nightjar.mast.downloader.tiles.auto.plan.LocationFix
import dev.nightjar.mast.downloader.tiles.auto.plan.PlaceDecision
import dev.nightjar.mast.downloader.tiles.auto.plan.StoredArea
import dev.nightjar.mast.downloader.tiles.auto.plan.VisibleArea
import dev.nightjar.mast.downloader.tiles.auto.plan.VisibleAreaPlanner
import dev.nightjar.mast.downloader.tiles.auto.plan.VisibleDecision
import dev.nightjar.mast.downloader.tiles.fetch.FailReason
import dev.nightjar.mast.downloader.tiles.fetch.TileFetchJob
import dev.nightjar.mast.downloader.tiles.fetch.TileFetchResult
import dev.nightjar.mast.downloader.tiles.plan.BoxKind
import dev.nightjar.mast.downloader.tiles.plan.BoxPlanner
import dev.nightjar.mast.downloader.tiles.plan.CircleArea
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import dev.nightjar.mast.downloader.tiles.provide.OfflineTileProvider
import dev.nightjar.mast.store.api.DataPackDao
import dev.nightjar.mast.store.api.TileBoxRow
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/** Queues the automatic download work. WorkManager does it in the app; tests record the calls. */
public fun interface WorkEnqueuer {
    public fun enqueue()
}

/** What the map shows about automatic downloads. */
public sealed interface AutoMapStatus {
    /** No automatic download is waiting or running. */
    public data object Idle : AutoMapStatus

    /** The map for a new area is downloading. The map shows a neutral line. */
    public data class Downloading(val boxId: Long, val doneTiles: Int, val totalTiles: Int) : AutoMapStatus

    /** An automatic download is waiting: no network, a stop of the work, or a failure. */
    public data object Waiting : AutoMapStatus

    /** The tile host does not match the tile path of the app. The map for the area cannot download. */
    public data object SourceUnavailable : AutoMapStatus

    /**
     * A tile file could not be written: the phone is short of storage. The box stays pending and
     * the next event runs it again.
     *
     * @property bytes An upper estimate of the storage that the rest of the box needs, more than 0.
     */
    public data class NeedsStorage(val bytes: Long) : AutoMapStatus {
        init {
            require(bytes > 0) { "A storage need is more than 0 bytes: $bytes" }
        }
    }
}

/** The answer of the downloader to a map position or to the area the map shows. */
public enum class MapPlanResult {
    /** The area was not covered. A download is queued for it. */
    Queued,

    /** A stored or planned area already holds it. Nothing was queued. */
    Covered,

    /** The position or the bounds cannot be used, for example an accuracy above 2 km. Nothing was queued. */
    Ignored,

    /** The allow-list has no real map tile host yet, so nothing was queued. */
    HostNotSet,
}

/** The end of one [AutoMapController.runPending] call. */
public enum class RunOutcome {
    /** Every automatic box is complete. */
    Done,

    /**
     * A box failed, for example because the network dropped or the tile source has no map. The boxes
     * stay pending. This does not queue anything: the worker ends with a failure result, so
     * WorkManager sets no backoff. The next event (a new place, an app start) runs the boxes again.
     */
    Retry,
}

/**
 * Downloads the offline map for new places by itself. There is no prompt and no setting.
 *
 * - [onFix] takes positions the app already receives, plans the 50 km circle around a position that
 *   no stored or planned area holds ([GpsAreaPlanner]) and queues the work. It never asks for a fix.
 * - [onVisibleArea] takes the area that the map shows once the camera has settled and plans the
 *   blocks of tiles that no stored or planned area holds ([VisibleAreaPlanner]).
 * - Each call is one try for one event. A call that cannot plan or queue does nothing more: the next
 *   event (a new place, a new camera position) tries again. There is no timer and no retry loop.
 * - [runPending] fetches every automatic box that is not complete, one after the other.
 * - Automatic boxes count toward [capBytes]; when the cap is passed, the least recently used
 *   automatic box goes first. Wide boxes that the user chose are never removed.
 * - Automatic boxes unused for 180 days are removed by [cleanUp].
 */
public class AutoMapController(
    private val dao: DataPackDao,
    private val fetchJob: TileFetchJob,
    private val provider: OfflineTileProvider,
    private val enqueuer: WorkEnqueuer,
    private val clock: () -> Long = System::currentTimeMillis,
    private val capBytes: Long = CAP_BYTES,
    /**
     * Runs when a [runPending] batch starts, before its first connection: the app counts the batch
     * on the egress grants. It does not suspend, so a cancel can never come between this hook and
     * the matching [onBatchEnd].
     */
    private val onBatchStart: () -> Unit = {},
    /**
     * Runs when a [runPending] batch ends, whatever the outcome, when [onBatchStart] returned: the
     * app ends the batch on the egress grants.
     */
    private val onBatchEnd: suspend () -> Unit = {},
    /** Takes one log line: fixed text, enums and counts only. */
    private val log: (String) -> Unit = { NjLog.i(TAG, it) },
) {
    private val planLock = Mutex()
    private val runLock = Mutex()
    private val mutableStatus = MutableStateFlow<AutoMapStatus>(AutoMapStatus.Idle)

    /** What the map shows: a neutral line while a box downloads. */
    public val status: StateFlow<AutoMapStatus> = mutableStatus.asStateFlow()

    /**
     * Plans and queues the 50 km circle around [fix] when no stored or planned area holds it. The
     * circle is split into downloads that stay within the tile host's limits, lowest zoom first.
     * Returns the decision.
     */
    public suspend fun onFix(fix: LocationFix): PlaceDecision = planLock.withLock {
        val decision = GpsAreaPlanner.decide(fix, coverageOf(dao.observeBoxes().first()))
        if (decision is PlaceDecision.Fetch) {
            for (part in decision.parts) fetchJob.register(BoxPlanner.planArea(BoxKind.AutoBox, part.box, part.zooms))
            mutableStatus.value = AutoMapStatus.Waiting
            enqueuer.enqueue()
        }
        decision
    }

    /**
     * Plans and queues the tiles of the area that the map shows, when no stored or planned area
     * holds some part of it at the zoom the map needs. Call it once when the camera settles.
     * Returns the decision.
     */
    public suspend fun onVisibleArea(area: VisibleArea): VisibleDecision = planLock.withLock {
        val decision = VisibleAreaPlanner.decide(area, coverageOf(dao.observeBoxes().first()))
        if (decision is VisibleDecision.Fetch) {
            fetchJob.register(BoxPlanner.planArea(BoxKind.AutoBox, decision.box, decision.zooms))
            mutableStatus.value = AutoMapStatus.Waiting
            enqueuer.enqueue()
        }
        decision
    }

    /** Fetches every automatic box that is not complete. Safe to call again at any time. */
    public suspend fun runPending(): RunOutcome = runLock.withLock {
        log("Map batch start")
        val started = startBatch()
        try {
            fetchPending().also { log("Map batch result: $it") }
        } catch (e: CancellationException) {
            log("Map batch cancelled")
            // The system stopped the work. The boxes stay pending; the status must not stay on "downloading".
            mutableStatus.value = AutoMapStatus.Waiting
            throw e
        } finally {
            if (started) endBatch()
        }
    }

    /**
     * Counts the batch on the egress grants. Returns false when the hook failed: then the batch
     * still runs, and the end hook is skipped so it never ends a count that another batch holds.
     * The grants of that batch then end at their time limit or when the app connection ends.
     */
    private fun startBatch(): Boolean = try {
        onBatchStart()
        true
    } catch (e: Exception) {
        log("Map batch start hook failed: ${e.javaClass.simpleName}")
        false
    }

    private suspend fun fetchPending(): RunOutcome {
        while (true) {
            val next = pending().firstOrNull() ?: break
            mutableStatus.value = AutoMapStatus.Downloading(next.id, next.doneCount, next.tileCount)
            val total = next.tileCount
            when (val result = fetchJob.run(next.id) { done ->
                mutableStatus.value = AutoMapStatus.Downloading(next.id, done, total)
            }) {
                // A box that reached the size limit of one download is marked partial and left
                // out of the pending list; go on with the next box.
                is TileFetchResult.Failed -> when (result.reason) {
                    FailReason.SizeLimit -> Unit
                    FailReason.SourceMissing -> {
                        mutableStatus.value = AutoMapStatus.SourceUnavailable
                        return RunOutcome.Retry
                    }

                    FailReason.Storage -> {
                        mutableStatus.value = AutoMapStatus.NeedsStorage(storageNeed(total, result.doneTiles))
                        return RunOutcome.Retry
                    }

                    else -> return waiting(RunOutcome.Retry)
                }

                is TileFetchResult.Complete -> enforceCap(keep = next.id)
            }
        }
        mutableStatus.value = AutoMapStatus.Idle
        return RunOutcome.Done
    }

    /** Ends the batch also after a cancel. A failing hook never changes the batch result. */
    private suspend fun endBatch() = withContext(NonCancellable) {
        log("Map batch end: the batch leaves the egress grants")
        try {
            onBatchEnd()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The bridge ends the grants itself when the app connection ends and at their time limit.
        }
    }

    /** Removes automatic boxes unused for 180 days. Returns how many were removed. */
    public suspend fun cleanUp(): Int {
        val now = clock()
        var removed = 0
        for (row in dao.observeBoxes().first()) {
            if (isAuto(row) && now - lastUse(row) >= OfflineTileProvider.STALE_AFTER_MS && provider.delete(row.id)) {
                removed++
            }
        }
        return removed
    }

    /** Removes least recently used automatic boxes until they fit in the cap. [keep] is never removed. */
    internal suspend fun enforceCap(keep: Long) {
        val auto = dao.observeBoxes().first().filter { isAuto(it) && it.state == TileFetchJob.STATE_COMPLETE }
        var total = auto.sumOf { it.bytes }
        for (row in auto.filter { it.id != keep }.sortedBy(::lastUse)) {
            if (total <= capBytes) break
            if (provider.delete(row.id)) total -= row.bytes
        }
    }

    /** The stored and planned boxes of every state, as the planners see them. */
    private fun coverageOf(rows: List<TileBoxRow>): CoverageIndex =
        CoverageIndex(rows.filter { isAuto(it) || isWide(it) }.map { StoredArea(boxOf(it), it.zmin..it.zmax) })

    /** The automatic boxes and the user's wide boxes that are not complete and did not stop at the size limit. */
    private suspend fun pending(): List<TileBoxRow> = dao.observeBoxes().first().filter {
        (isAuto(it) || isWide(it)) && it.state != TileFetchJob.STATE_COMPLETE && it.state != TileFetchJob.STATE_PARTIAL
    }

    private fun waiting(outcome: RunOutcome): RunOutcome {
        mutableStatus.value = AutoMapStatus.Waiting
        return outcome
    }

    public companion object {
        /**
         * An upper estimate of the storage that the tiles left in a box need: the tiles not stored
         * yet at [BoxPlanner.HIGH_BYTES_PER_TILE] each. At least one tile, so the value is never 0.
         */
        internal fun storageNeed(totalTiles: Int, doneTiles: Int): Long =
            (totalTiles.toLong() - doneTiles.toLong()).coerceAtLeast(1L) * BoxPlanner.HIGH_BYTES_PER_TILE

        /** Zoom range of the circle around a new place: the whole range of the tile source. */
        public val AUTO_ZOOMS: IntRange = CircleArea.ZOOMS

        /** Storage cap for automatic boxes: 1 GB. */
        public const val CAP_BYTES: Long = 1_000_000_000L

        private const val ROW_AUTO = "auto"
        private const val TAG = "NjAutoMap"

        internal fun isAuto(row: TileBoxRow): Boolean = row.kind == ROW_AUTO

        internal fun isWide(row: TileBoxRow): Boolean = TileFetchJob.boxKind(row.kind) == BoxKind.TilesBox

        private fun lastUse(row: TileBoxRow): Long = row.lastUsedMs ?: row.createdMs

        private fun boxOf(row: TileBoxRow): GeoBox =
            GeoBox(south = row.south, west = row.west, north = row.north, east = row.east)
    }
}
