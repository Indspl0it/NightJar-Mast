package dev.nightjar.mast.app.wiring.correlation

import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.service.detection.IncidentFeed
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import nightjar.contract.v1.CellKey
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Copies the cells of the open tower incidents into the context records, so that analyzers read
 * them as `SimContext.suspectCells`.
 *
 * - Until the incident feed is ready, every SIM has unknown suspect cells (null).
 * - When it is ready, each SIM gets the cells of its open incidents of a tower type
 *   ([TOWER_TYPES]) that the user did not mark as a false alarm, newest incident first, at most
 *   [SimContext.MAX_SUSPECT_CELLS]. A device-wide incident names no SIM, so it adds no cell.
 * - A failure of the feed sets the cells back to unknown and collects again at the next resume event (app in the foreground, phone unlocked, bridge up).
 * - [stop], or the end of the start scope, ends the copy and sets every SIM back to unknown cells.
 * - It only reads incidents. It never changes them.
 */
@Singleton
class SuspectCellsFeed internal constructor(
    private val records: () -> ContextRecords,
    private val feed: () -> IncidentFeed,
    private val resume: ResumeSignal,
) {
    @Inject
    constructor(records: Provider<ContextRecords>, feed: Provider<IncidentFeed>, resume: ResumeSignal) :
        this(records = { records.get() }, feed = { feed.get() }, resume = resume)

    private val lock = Any()

    /** The running copy, or null. Guarded by [lock]. */
    private var job: Job? = null

    /** The records that the running copy writes, so that its end can set them back to unknown. */
    @Volatile
    private var target: ContextRecords? = null

    /**
     * Starts the copy in [scope]. A call while the copy runs does nothing. After [stop], or after
     * [scope] was cancelled, a new call starts it again.
     */
    fun start(scope: CoroutineScope) {
        synchronized(lock) {
            if (job?.isActive == true) return
            val started = scope.launch { copyLoop() }
            job = started
            started.invokeOnCompletion { ended(started) }
        }
    }

    /**
     * Stops the copy and sets the suspect cells of every SIM back to unknown (null), because
     * nothing follows the incidents any more. A call when the copy does not run does nothing.
     */
    fun stop() {
        val running = synchronized(lock) { job.also { job = null } } ?: return
        running.cancel()
    }

    private suspend fun copyLoop() {
        // A records lookup that fails ends the try. The next resume event starts it again.
        resume.runOnEachEvent {
            val records = records()
            target = records
            try {
                val source = feed()
                combine(source.ready, source.open) { ready, open -> if (ready) open else null }
                    .distinctUntilChanged()
                    .collect { open -> apply(records, open) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Unknown is never "no suspect cell".
                apply(records, null)
            }
        }
    }

    /**
     * The end of a copy (stop, scope cancelled): unknown cells, unless a newer copy already runs
     * and owns the records.
     */
    private fun ended(finished: Job) {
        synchronized(lock) {
            if (job === finished) job = null
            if (job != null) return
            val records = target ?: return
            try {
                apply(records, null)
            } catch (_: Exception) {
                // The records are gone with the process: nothing to reset.
            }
        }
    }

    private fun apply(target: ContextRecords, open: List<Incident>?) {
        for (slot in target.slots) target.setSuspectCells(slot, open?.let { suspectCells(it, slot) })
    }

    companion object {
        /** The incident types that point at a tower. */
        val TOWER_TYPES: Set<IncidentType> = setOf(
            IncidentType.UNTRUSTED_TOWER,
            IncidentType.ENCRYPTION_OFF,
            IncidentType.SIM_ID_REQUESTED,
        )

        /** The cells of the open tower incidents of [sim] in [open] (newest first), bounded. */
        fun suspectCells(open: List<Incident>, sim: SimSlot): List<CellKey> =
            open.asSequence()
                .filter { it.open && it.type in TOWER_TYPES && it.userVerdict != UserVerdict.FALSE_ALARM && sim in it.sims }
                .flatMap { it.cells.asSequence() }
                .distinct()
                .take(SimContext.MAX_SUSPECT_CELLS)
                .toList()
    }
}
