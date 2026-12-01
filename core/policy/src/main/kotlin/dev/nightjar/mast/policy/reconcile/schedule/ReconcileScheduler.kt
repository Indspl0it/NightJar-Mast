package dev.nightjar.mast.policy.reconcile.schedule

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Runs one reconcile pass for one SIM. The diff and plan step implements it. */
fun interface ReconcileRunner {
    /**
     * Checks [sim] once. [causes] holds every cause that came in since the previous run of this SIM.
     * It has at least one entry.
     */
    suspend fun run(sim: SimSlot, causes: Set<TriggerCause>)
}

/**
 * The SIM slots that a trigger without a SIM applies to. The app lists the active SIM slots, and
 * [SimSlot.DEVICE] when device-wide features have desired values.
 */
fun interface SimRoster {
    fun sims(): List<SimSlot>
}

/**
 * Starts reconcile runs, one SIM at a time, and joins requests that come while a pass runs.
 *
 * Each SIM has its own lane: one coroutine that runs the passes of that SIM in order. A lane runs
 * at most one pass at a time and keeps at most one pass waiting. A request that comes while a pass
 * runs adds its cause to the waiting pass, so a burst of requests gives at most two passes: the
 * one that runs and one more. Lanes of different SIMs run side by side, so a slow SIM never
 * delays another SIM, and the passes of one SIM always run in request order.
 *
 * A pass starts at once on its request: the lane has no wait before or after a pass. The drift
 * ledger stops a feature that the phone resets two times in a row.
 *
 * A pass that throws is logged and the lane goes on with the next request. [request] never
 * suspends and never waits for a pass. When [scope] is cancelled, the lanes stop and new requests
 * are dropped.
 *
 * @param scope The scope of the lanes. The app gives it the injected policy dispatcher.
 * @param roster The SIMs that a request without a SIM applies to.
 * @param runner The pass itself.
 */
class ReconcileScheduler(
    private val scope: CoroutineScope,
    private val roster: SimRoster,
    private val runner: ReconcileRunner,
) {
    private val lock = Any()

    // Guarded by lock.
    private val lanes = LinkedHashMap<SimSlot, Lane>()

    /** Asks for a pass of [trigger]'s SIM, or of every SIM in the roster when it names none. */
    fun request(trigger: ReconcileTrigger) {
        val sims = trigger.sim?.let { listOf(it) } ?: roster.sims().distinct()
        for (sim in sims) {
            val lane = synchronized(lock) {
                val lane = lanes[sim] ?: newLane(sim) ?: return@synchronized null
                lane.pending += trigger.cause
                lane
            } ?: continue
            // Sent after the cause is added, so the lane always sees the cause when it wakes.
            lane.wake.trySend(Unit)
        }
    }

    /** Asks for a pass of every SIM for a reason of the reconciler API. */
    fun request(reason: ReconcileReason) {
        request(ReconcileTrigger(TriggerCause.of(reason)))
    }

    /** The SIMs that have a lane. For tests and diagnostics. */
    fun laneSims(): List<SimSlot> = synchronized(lock) { lanes.keys.toList() }

    /** Makes the lane of [sim], or returns null when the lane limit is reached. Call with the lock held. */
    private fun newLane(sim: SimSlot): Lane? {
        if (lanes.size >= MAX_LANES) {
            NjLog.w(TAG, "Too many SIM lanes; a reconcile request for slot ${sim.index} is dropped.")
            return null
        }
        val lane = Lane(sim)
        lanes[sim] = lane
        scope.launch { lane.loop() }
        return lane
    }

    private inner class Lane(val sim: SimSlot) {
        /** The causes of the waiting pass. Guarded by lock. */
        val pending = LinkedHashSet<TriggerCause>()

        /** Holds at most one wake-up, so at most one pass waits. */
        val wake = Channel<Unit>(Channel.CONFLATED)

        suspend fun loop() {
            // The channel is never closed: the loop ends when the scope is cancelled.
            while (true) {
                wake.receive()
                val causes = synchronized(lock) {
                    val taken = pending.toSet()
                    pending.clear()
                    taken
                }
                // A wake-up whose causes an earlier pass already took has nothing left to do.
                if (causes.isEmpty()) continue
                try {
                    runner.run(sim, causes)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    NjLog.w(TAG, "A reconcile pass for slot ${sim.index} failed. The next request starts a pass.", e)
                }
            }
        }
    }

    companion object {
        /** The most lanes. Phones have at most a few SIM slots plus the device-wide lane. */
        const val MAX_LANES: Int = 16

        private const val TAG: String = "ReconcileScheduler"
    }
}
