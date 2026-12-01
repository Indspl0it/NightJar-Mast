package dev.nightjar.mast.policy.reconcile.diff

import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Remembers which features the user changed, so that the reconciler can tell a user change from an
 * automatic one for each feature and not for the whole pass.
 *
 * A change that the user asked for applies at once and ends a hold of the drift ledger. A change
 * that an overlay, a lockdown on attack or a drift repair makes does not. Several causes can share
 * one reconcile pass, so the flag belongs to the feature, never to the pass.
 *
 * Only the user entry points of the policy engine (a shield switch, a level change, a lockdown
 * start or end) mark. A mark stays until the change is applied, so a change that waited for a call
 * or for a hook is still a user change when it runs.
 *
 * A pass clears only the marks that were made before it started. Each mark gets a number from a
 * counter, and [beginPass] gives the pass the last number. A user change that a pass sees half way
 * through the write is therefore never cleared by that pass: the next pass applies it as the
 * user's change.
 *
 * @param slots The SIM slots. [SimSlot.DEVICE] means every slot.
 */
class UserChangeLedger(private val slots: () -> List<SimSlot> = { emptyList() }) {
    private val features = ConcurrentHashMap.newKeySet<Pair<String, SimSlot>>()
    private val marks = AtomicLong(0L)

    // The number of the newest whole-SIM mark of each SIM.
    private val wholeSims = ConcurrentHashMap<SimSlot, Long>()

    /** The user changed [featureId] on [sim]. [SimSlot.DEVICE] marks every slot and the device lane. */
    fun markFeature(featureId: String, sim: SimSlot) {
        for (slot in expand(sim)) features += featureId to slot
    }

    /** The user changed the level or the lockdown of [sim]: every feature of it is a user change. */
    fun markSim(sim: SimSlot) {
        val number = marks.incrementAndGet()
        for (slot in expand(sim)) wholeSims[slot] = number
    }

    /** True when the wanted value of [featureId] on [sim] comes from a user change that is not applied yet. */
    fun isUserChange(featureId: String, sim: SimSlot): Boolean =
        wholeSims.containsKey(sim) || (featureId to sim) in features

    /** The change of [featureId] on [sim] is applied or no longer wanted. */
    fun settle(featureId: String, sim: SimSlot) {
        features -= featureId to sim
    }

    /** A pass starts. The result goes to [endPass]: the marks made from now on are not the pass's to clear. */
    fun beginPass(): Long = marks.get()

    /**
     * A pass of [sim] ended. The whole-SIM mark ends with it, except when the mark is newer than
     * the pass: [passStart] is the value that [beginPass] gave when the pass started.
     */
    fun endPass(sim: SimSlot, passStart: Long) {
        wholeSims.computeIfPresent(sim) { _, number -> if (number <= passStart) null else number }
    }

    private fun expand(sim: SimSlot): List<SimSlot> =
        if (sim.isDevice) slots() + SimSlot.DEVICE else listOf(sim)

    companion object {
        /** The journal trigger text of a change that the user asked for. */
        const val USER_TRIGGER: String = "user"
    }
}
