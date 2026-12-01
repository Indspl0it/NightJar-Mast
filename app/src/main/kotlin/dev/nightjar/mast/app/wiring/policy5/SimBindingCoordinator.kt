package dev.nightjar.mast.app.wiring.policy5

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import dev.nightjar.mast.policy.sim.SimBindingChange
import dev.nightjar.mast.policy.sim.SimBindingResult
import dev.nightjar.mast.policy.sim.SimPolicyBinder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nightjar.contract.v1.IdHash

/**
 * Joins the SIM policy binder to the reconciler, so the policy of one card never applies to
 * another card.
 *
 * The rule: a SIM pass plans only for a settled card. A slot is settled when
 * - the binder has bound a card to it,
 * - the card in the slot now is that bound card (same serial number hash), and
 * - no binding change for the slot is in progress.
 *
 * A binding change goes in this order. Steps 1 and 2 run under [bindingLock]; the merge does not:
 * 1. Every slot whose card differs from the bound card is marked as changing. Passes for it stop.
 * 2. The binder writes the policy of the new card (or clears the empty slot) with no desired entries.
 * 3. [refresh] merges and writes the desired state again, from the new card's level and overrides.
 *    A merge that started before step 2 finishes first, and this merge then replaces its result.
 *    A level tap or a Lockdown change can take the lock during this step.
 * 4. The marks are removed and one SIM-change pass is asked for each changed slot that is bound.
 *    The requests are merged per slot, so none is lost in a burst.
 *
 * So the bus SIM change event no longer starts a pass ([SimSafeBusTriggerSource] drops it): this
 * class and the binder are the only SIM-change triggers, and their passes come after the commit.
 *
 * A slot whose new policy could not be written stays blocked (no pass, no plan) until a later
 * change for that slot is written. The app start clears the block: the binder then adopts the card.
 *
 * It also asks for a pass of each slot that the binder binds without a change: a slot it adopts,
 * and the slots it loads from its file at the first start. The boot pass can come before that and
 * then has only the device lane.
 *
 * @param binder The SIM policy binder.
 * @param physical The SIM slots that the SIM provider reports now.
 * @param refresh Merges and commits the desired state of every SIM. It must not throw, except for
 *   cancellation; a failure is logged and the slots stay with no desired entries.
 */
class SimBindingCoordinator(
    private val binder: SimPolicyBinder,
    private val physical: () -> List<SimInfo>,
    private val refresh: suspend () -> Unit,
) : ReconcileTriggerSource {
    /**
     * Held for each binding decision (steps 1 and 2), never for the merge. A level write and a
     * Lockdown start, stop or expiry hold it too, so they never write the old card's level over the
     * new card.
     */
    val bindingLock: Mutex = Mutex()

    /** The slots with a binding change in progress, each with the number of changes that mark it. */
    private val changing = MutableStateFlow<Map<SimSlot, Int>>(emptyMap())
    private val blocked = MutableStateFlow<Set<SimSlot>>(emptySet())

    /** The slots that wait for a SIM-change pass. Bounded by the number of SIM slots. */
    private val pending = MutableStateFlow<Set<SimSlot>>(emptySet())

    override val name: String = "sim_policy_binding"

    override fun triggers(): Flow<ReconcileTrigger> = merge(binder.triggers(), pendingTriggers())

    /** The slots that stay blocked after a failed write. For tests and diagnostics. */
    fun blockedSlots(): Set<SimSlot> = blocked.value

    /** True after the first list of slots was applied: the binder has loaded its stored bindings. */
    private val firstApplied = MutableStateFlow(false)

    /**
     * Returns after the first list of slots was applied, so the binder knows the bound cards. The
     * app start follows the slots at once, so this ends soon after the process starts.
     */
    suspend fun awaitFirstBinding() {
        firstApplied.first { it }
    }

    /** Applies each list of [slots] in [scope], one at a time. */
    fun follow(scope: CoroutineScope, slots: Flow<List<SimInfo>>): Job = scope.launch {
        slots.collect { onSlots(it) }
    }

    /**
     * Applies one list of SIM slots. See the class description for the order.
     *
     * Only the binding decision runs under [bindingLock]: read the bound cards, mark the moving
     * slots, and let the binder write the new card's policy. The merge runs after the lock is
     * released, so a level tap or a Lockdown change never waits behind it. The moving slots stay
     * marked until the merge ends, so no pass plans for them in between.
     *
     * Every change merges, also when a newer change started meanwhile. The merges run one at a time
     * (the refresher holds its own lock) and each reads the store again, so the merge of the newest
     * change always runs last and its result stays. A skipped merge could leave a slot of the older
     * change that the newer change does not move with no desired entries, and its pass would plan
     * nothing for it.
     */
    suspend fun onSlots(slotList: List<SimInfo>) {
        var moving: Set<SimSlot> = emptySet()
        var marked = false
        val decided = try {
            bindingLock.withLock {
                val before = binder.bound.value
                moving = movingSlots(before, slotList)
                markChanging(moving)
                marked = true
                Decided(before, binder.apply(slotList))
            }.also {
                runRefresh()
                // Blocked before the marks go, so a failed slot never plans in between.
                recordBlocked(it.results)
            }
        } finally {
            // Removed before the passes are asked for, so the passes may plan.
            if (marked) unmarkChanging(moving)
            // The binder tried its load (a failed write still loaded the stored bindings).
            firstApplied.value = true
        }
        askPasses(decided.before, moving, decided.results)
    }

    /** The result of one binding decision. */
    private class Decided(val before: Map<SimSlot, String>, val results: List<SimBindingResult>)

    /** Counts each mark, so two overlapping changes of one slot never clear each other's mark. */
    private fun markChanging(slots: Set<SimSlot>) {
        if (slots.isEmpty()) return
        changing.update { current -> current + slots.associateWith { (current[it] ?: 0) + 1 } }
    }

    private fun unmarkChanging(slots: Set<SimSlot>) {
        if (slots.isEmpty()) return
        changing.update { current ->
            val out = current.toMutableMap()
            for (slot in slots) {
                val left = (out[slot] ?: 0) - 1
                if (left > 0) out[slot] = left else out.remove(slot)
            }
            out
        }
    }

    /**
     * True when a pass of [sim] may plan now. The device lane always may: a card change does not
     * change device-wide features. A SIM lane may when a card is present in the slot, no change of
     * the slot is in progress or failed, and the card is the bound card.
     *
     * Without the privileged phone-state permission the framework gives no card serial number, so
     * the binder can bind no card. A present card without a readable serial number in a slot with
     * no bound card is then planned on its slot, so the shields that the screen shows as on are
     * really applied.
     */
    fun mayPlan(sim: SimSlot): Boolean {
        if (sim.isDevice) return true
        if (sim in changing.value || sim in blocked.value) return false
        val info = physicalInfo(sim) ?: return false
        if (!info.present) return false
        val bound = binder.bound.value[sim]
        val hash = hexOf(info.iccidHash)
        // A bound card whose hash is not readable now (for example a PIN prompt) waits.
        return if (hash == null) bound == null else bound == hash
    }

    /** The present SIM slots that the SIM provider reports now. The reconcile roster adds them. */
    fun presentSlots(): List<SimSlot> = try {
        physical().filter { it.present && !it.slot.isDevice }.map { it.slot }.distinct()
    } catch (_: RuntimeException) {
        emptyList()
    }

    private suspend fun runRefresh() {
        try {
            refresh()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The desired state could not be merged after a SIM change.", e)
        }
    }

    private fun recordBlocked(results: List<SimBindingResult>) {
        val failed = results.filter { !it.saved }.map { it.slot }.toSet()
        val written = results.filter { it.saved }.map { it.slot }.toSet()
        if (failed.isNotEmpty()) {
            NjLog.w(TAG, "The policy of ${failed.size} SIM slot(s) was not written. They get no plan.")
        }
        blocked.update { (it - written) + failed }
    }

    private fun askPasses(before: Map<SimSlot, String>, moving: Set<SimSlot>, results: List<SimBindingResult>) {
        val after = binder.bound.value
        // Loaded at the first start, or adopted: bound now, with no write of the binder.
        val loaded = after.keys.filter { it !in before && results.none { r -> r.slot == it } }
        val adopted = results.filter { it.change == SimBindingChange.ADOPTED }.map { it.slot }
        val ask = (moving + loaded + adopted).filter { it in after && it !in blocked.value }
        if (ask.isEmpty()) return
        // Merged per slot: a burst of changes never drops the request of one slot.
        pending.update { it + ask }
    }

    /**
     * One SIM-change trigger per slot in [pending]. The set is taken whole at each new value, so a
     * slot asked for twice before the scheduler reads it gets one pass, and no slot is lost.
     */
    private fun pendingTriggers(): Flow<ReconcileTrigger> = flow {
        pending.collect { current ->
            if (current.isEmpty()) return@collect
            val taken = pending.getAndUpdate { emptySet() }
            for (slot in taken.sortedBy { it.index }) emit(ReconcileTrigger(TriggerCause.SIM_CHANGED, slot))
        }
    }

    private fun physicalInfo(sim: SimSlot): SimInfo? {
        val infos = try {
            physical()
        } catch (_: RuntimeException) {
            return null
        }
        // Two reports of one slot are not trusted.
        return infos.filter { it.slot == sim }.singleOrNull()
    }

    companion object {
        private const val TAG: String = "NjSimBinding"

        private const val HASH_BYTES: Int = 16

        /** The lower-case hex of a 16-byte hash, or null when it is absent or has another size. */
        fun hexOf(hash: IdHash?): String? {
            val bytes = hash?.value_ ?: return null
            if (bytes.size != HASH_BYTES) return null
            return bytes.hex()
        }

        /**
         * The slots whose card can change in this list: the card hash in the list differs from the
         * bound hash. An empty slot, a card without a readable hash and a slot that the list no
         * longer reports all count as different from a bound card. It marks more slots than the
         * binder changes, never fewer: an extra mark only holds passes back during the change.
         */
        fun movingSlots(bound: Map<SimSlot, String>, slotList: List<SimInfo>): Set<SimSlot> {
            val out = HashSet<SimSlot>()
            val listed = slotList.filter { !it.slot.isDevice }.groupBy { it.slot }
            for ((slot, infos) in listed) {
                val info = infos.singleOrNull()
                val incoming = if (info != null && info.present) hexOf(info.iccidHash) else null
                if (info == null || incoming != bound[slot]) out += slot
            }
            for (slot in bound.keys) if (slot !in listed) out += slot
            return out
        }
    }
}
