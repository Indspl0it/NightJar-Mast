package dev.nightjar.mast.app.wiring.attacklockdown

import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.policy.lockdown.onattack.AttackLockdownResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Feeds the incident changes of the correlator to "Lock down on attack".
 *
 * - An opened or updated incident goes to [onIncident]. A closed incident is not an attack any
 *   more, so it is not sent.
 * - [onIncident] can take a long time (it starts a Lockdown). The reader of the change
 *   stream never waits for it: changes go into a queue of [QUEUE_CAPACITY] that one worker
 *   drains. When the queue is full, the new change is dropped and counted; the next report of
 *   that incident tries again.
 * - A failing call is logged and counted, and the next change still runs. A change stream that
 *   fails or ends is collected again at the next [resume] event (app in the
 *   foreground, phone unlocked, bridge session up), never on a timer.
 *
 * @param updates the incident change stream. Called again after each failure.
 * @param onIncident "Lock down on attack" for one incident report.
 * @param resume the events after which a failed or ended stream is collected again.
 */
class AttackLockdownFeed(
    private val updates: () -> Flow<IncidentUpdate>,
    private val onIncident: suspend (Incident) -> List<AttackLockdownResult>,
    private val resume: ResumeSignal,
) {
    private val queue = Channel<Incident>(QUEUE_CAPACITY)
    private val droppedCount = AtomicLong(0L)
    private val failed = AtomicLong(0L)

    /** The changes dropped because the queue was full. */
    val dropped: Long
        get() = droppedCount.get()

    /** The calls and stream runs that failed. */
    val failures: Long
        get() = failed.get()

    /** Starts the reader and the worker in [scope]. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        launch { work() }
        resume.runOnEachEvent(
            onFailure = { e ->
                NjLog.w(TAG, "The incident changes cannot be read. Lock down on attack waits for the next event.", e)
                failed.incrementAndGet()
            },
        ) {
            updates().collect { update ->
                if (update.change != IncidentChange.CLOSED && queue.trySend(update.incident).isFailure) {
                    droppedCount.incrementAndGet()
                }
            }
            // The stream ended without an error. Count it, then wait for an event.
            failed.incrementAndGet()
        }
    }

    private suspend fun work() {
        for (incident in queue) {
            try {
                onIncident(incident)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                failed.incrementAndGet()
                NjLog.w(TAG, "Lock down on attack failed for one incident report.", e)
            }
        }
    }

    companion object {
        private const val TAG: String = "AttackLockdownFeed"

        /** The changes that wait for the worker. */
        const val QUEUE_CAPACITY: Int = 64
    }
}
