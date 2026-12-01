package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.LocationDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch

/**
 * The serving cells that NightJar has no position for yet, once each time the serving cell of a
 * SIM changes to such a cell. [keys] gives the serving cell key of each report; [placed] tells
 * whether the cell already has a position. Pure, for tests.
 */
internal fun unplacedCellChanges(keys: Flow<Pair<Int, String>>, placed: suspend (String) -> Boolean): Flow<Unit> =
    channelFlow {
        val last = HashMap<Int, String>()
        keys.collect { (sim, key) ->
            if (last[sim] == key) return@collect
            last[sim] = key
            if (!placed(key)) send(Unit)
        }
    }

/**
 * Asks for one satellite fix when a tower position needs one. It does nothing else: no receiver
 * runs for it between two requests, and no timer starts it.
 *
 * A request starts only when the serving cell of a SIM changes to a cell that has no position and
 * the newest stored fix is older than [STALE_MS] (or there is none). A fresh passive fix next to the
 * new cell is enough, and it costs no battery. While one request runs, changes that come after it
 * collapse into one more check, so a burst of cell changes makes at most one extra request.
 *
 * The map screen owns the continuous request while it is visible. This class never asks for one.
 *
 * @param bus the event bus with the serving cell reports.
 * @param cells the cells, to tell if a cell has a position.
 * @param lastFixMs the time of the newest stored fix, or null when there is none.
 * @param nowMs the wall clock.
 * @param request asks for one satellite fix and stores it.
 */
class TowerFixRequester(
    private val bus: () -> EventBus,
    private val cells: () -> CellDao,
    private val lastFixMs: suspend () -> Long?,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val request: suspend () -> Unit,
) {
    /** Starts the watch in [scope]. It ends with the scope. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        val keys = bus().events(EventFilter(types = setOf(EventType.CELL_OBSERVED)))
            .filter { it.sim >= 0 && it.cell_observed?.serving == true }
            .mapNotNull { event -> event.cell_observed?.cell?.let(CellKeys::fromProto)?.let { event.sim to it } }
        unplacedCellChanges(keys) { key ->
            cells().cell(key)?.let { it.approxLat != null && it.approxLon != null } == true
        }.conflate().collect { onUnplacedCell() }
    }

    /** One serving-cell change to a cell without a position. */
    internal suspend fun onUnplacedCell() {
        val last = try {
            lastFixMs()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The newest fix cannot be read.", e)
            null
        }
        if (last != null && nowMs() - last in 0..STALE_MS) return
        try {
            request()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The satellite fix for a new cell failed.", e)
        }
    }

    companion object {
        /** A stored fix newer than this is close enough in time to place a new cell. */
        const val STALE_MS: Long = 2 * 60_000L

        private const val TAG = "TowerFixRequester"

        /** The time of the newest stored fix of [locations], or null. */
        suspend fun newestFixMs(locations: LocationDao): Long? = locations.latestFix()?.tsMs
    }
}
