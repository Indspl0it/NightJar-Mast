package dev.nightjar.mast.policy.sim

import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.SimRoster
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nightjar.contract.v1.IdHash

/** What the binder did for one SIM slot. */
enum class SimBindingChange {
    /** A card that NightJar never saw: the slot gets level Guard with no overrides. */
    NEW_SIM,

    /** A known card: its stored level and overrides apply to the slot. */
    KNOWN_SIM,

    /**
     * The first sight of a slot without history (first start or a lost binding file): the current
     * policy of the slot stays and is stored for the card.
     */
    ADOPTED,

    /** The card left the slot: its policy is stored and no plan targets the empty slot. */
    REMOVED,
}

/**
 * The result for one slot.
 *
 * @property slot The SIM slot.
 * @property change What happened.
 * @property saved False when the policy state of the slot could not be written. The slot then has
 *   no reconcile request.
 */
data class SimBindingResult(val slot: SimSlot, val change: SimBindingChange, val saved: Boolean)

/**
 * Keys the policy to the SIM card (by the keyed hash of its serial number), not to the slot.
 *
 * - A new card gets the default level ([PolicyStateRepository.DEFAULT_LEVEL], Guard) with no
 *   overrides, and a reconcile run is requested for its slot only.
 * - A known card that comes back, in the same or another slot, gets its stored level and overrides
 *   in the new slot, and a reconcile run is requested for that slot.
 * - When a card leaves a slot, its level and overrides are stored first. The empty slot loses its
 *   desired state entries and its overrides, so no plan targets it, and [sims] no longer lists it.
 *   The enforcement journal is not touched: the records of the slot stay revertible.
 * - A Lockdown never moves with a card: a new or returning card starts without one.
 * - A present card whose hash is not readable yet (for example a SIM PIN prompt) changes nothing
 *   until the hash is known. A hash that is not 16 bytes counts as not readable. When two slots
 *   report the same card, the lower slot keeps it and the other slot waits.
 * - A slot without history (first start, or a binding file that cannot be read) adopts the card in
 *   it and keeps the current policy of the slot, so an update never resets the user's level.
 *
 * It is a [ReconcileTriggerSource] (its requests come after the policy of the slot is written) and
 * a [SimRoster] (the bound slots and [SimSlot.DEVICE]).
 *
 * Durability: the bindings and records are written to [persistence] after each change. When that
 * write fails, they stay in force until the app stops, and the next start adopts the cards again.
 *
 * @param slots The SIM slots from the SIM provider.
 * @param repository The policy state store.
 * @param overrides The user override store.
 * @param persistence Where the bindings are kept.
 * @param clock The wall clock.
 */
class SimPolicyBinder(
    private val slots: StateFlow<List<SimInfo>>,
    private val repository: PolicyStateRepository,
    private val overrides: ShieldOverrideStore,
    private val persistence: SimBindingPersistence,
    private val clock: PolicyClock,
) : ReconcileTriggerSource, SimRoster {
    private val mutex = Mutex()

    // Guarded by mutex.
    private var state = SimBindingState.EMPTY
    private var loaded = false

    private val requests = Channel<ReconcileTrigger>(capacity = MAX_PENDING_REQUESTS, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val boundState = MutableStateFlow<Map<SimSlot, String>>(emptyMap())

    override val name: String = "sim_policy_binding"

    /** The card hash in each slot that has a bound card. */
    val bound: StateFlow<Map<SimSlot, String>> = boundState.asStateFlow()

    override fun triggers(): Flow<ReconcileTrigger> = requests.receiveAsFlow()

    /** The bound slots in index order, then [SimSlot.DEVICE]. An empty slot is never listed. */
    override fun sims(): List<SimSlot> = boundState.value.keys.sortedBy { it.index } + SimSlot.DEVICE

    /** True when [slot] holds a bound card, so a plan may target it. */
    fun isBound(slot: SimSlot): Boolean = slot in boundState.value

    /** Loads the stored bindings and then follows every change of [slots], in [scope]. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        slots.collect { apply(it) }
    }

    /** Applies one list of SIM slots and returns what changed. */
    suspend fun apply(slotList: List<SimInfo>): List<SimBindingResult> = mutex.withLock {
        loadLocked()
        val now = clock.wallMs()
        val incoming = incomingOf(slotList)
        val changed = incoming.filter { (slot, hash) -> slot !in state.bindings || state.bindings[slot] != hash }.keys
            .sortedBy { it.index }
        if (changed.isEmpty()) return@withLock emptyList()
        val records = LinkedHashMap(state.records)
        val bindings = LinkedHashMap(state.bindings)
        // Store every card that leaves a slot before any card moves in, so a swap keeps both.
        for (slot in changed) {
            val old = bindings[slot] ?: continue
            snapshot(slot, now)?.let { records[old] = it }
        }
        val results = ArrayList<SimBindingResult>()
        for (slot in changed) {
            val hash = incoming[slot]
            val known = slot in bindings
            when {
                hash == null -> {
                    bindings[slot] = null
                    results += SimBindingResult(slot, SimBindingChange.REMOVED, clear(slot, now))
                }
                !known && hash !in records -> {
                    bindings[slot] = hash
                    snapshot(slot, now)?.let { records[hash] = it }
                    results += SimBindingResult(slot, SimBindingChange.ADOPTED, saved = true)
                }
                else -> {
                    val record = records[hash]
                    val target = record ?: SimPolicyRecord(PolicyStateRepository.DEFAULT_LEVEL, emptyMap(), now)
                    bindings[slot] = hash
                    records[hash] = target.copy(lastSeenMs = now)
                    val saved = applyRecord(slot, target, now)
                    if (saved) requests.trySend(ReconcileTrigger(TriggerCause.SIM_CHANGED, slot))
                    val change = if (record == null) SimBindingChange.NEW_SIM else SimBindingChange.KNOWN_SIM
                    results += SimBindingResult(slot, change, saved)
                }
            }
        }
        state = SimBindingState(bindings, prune(records, bindings))
        publishLocked()
        save()
        results
    }

    /**
     * The card hash of each slot in [slotList]: the hex hash for a present card, null for an empty
     * slot. A present card without a readable hash, a second report of a slot, a second slot with
     * the same card and the device slot are left out, so they change nothing.
     */
    private fun incomingOf(slotList: List<SimInfo>): Map<SimSlot, String?> {
        val out = LinkedHashMap<SimSlot, String?>()
        val taken = HashSet<String>()
        for (info in slotList.sortedBy { it.slot.index }) {
            val slot = info.slot
            if (slot.isDevice || slot.index >= MAX_SLOTS || slot in out) continue
            if (!info.present) {
                out[slot] = null
                continue
            }
            val hash = hexOf(info.iccidHash) ?: continue
            if (!taken.add(hash)) continue
            out[slot] = hash
        }
        // A slot that the provider no longer lists is empty.
        for ((slot, hash) in state.bindings) {
            if (hash != null && slot !in out && slotList.none { it.slot == slot }) out[slot] = null
        }
        return out
    }

    /** The current level and overrides of [slot], or null when its state cannot be read. */
    private suspend fun snapshot(slot: SimSlot, now: Long): SimPolicyRecord? = try {
        overrides.load()
        SimPolicyRecord(repository.load(slot).level, overrides.forSim(slot), now)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The policy of a SIM slot cannot be read. Its card keeps the older record.", e)
        null
    }

    /** Writes [record] as the policy of [slot]: level, no Lockdown, its overrides. */
    private suspend fun applyRecord(slot: SimSlot, record: SimPolicyRecord, now: Long): Boolean = try {
        overrides.load()
        overrides.reset(slot)
        for ((key, value) in record.overrides.toSortedMap()) overrides.set(slot, key, value)
        // The desired entries of the previous card must never apply to this card. The policy engine
        // computes the new entries on the desired-state-changed event of this commit.
        repository.commit(PolicyState(slot, record.level, lockdown = null, updatedMs = now), emptyList())
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The policy of a new SIM card cannot be written.", e)
        false
    }

    /** Removes the desired entries and overrides of the empty [slot]. It keeps the level row. */
    private suspend fun clear(slot: SimSlot, now: Long): Boolean = try {
        overrides.load()
        overrides.reset(slot)
        val level = repository.load(slot).level
        repository.commit(PolicyState(slot, level, lockdown = null, updatedMs = now), emptyList())
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The policy of an empty SIM slot cannot be cleared.", e)
        false
    }

    private suspend fun loadLocked() {
        if (loaded) return
        loaded = true
        val stored = try {
            persistence.load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NjLog.w(TAG, "The SIM bindings cannot be read. The cards in the slots are adopted.", e)
            null
        }
        state = stored ?: SimBindingState.EMPTY
        publishLocked()
    }

    private suspend fun save() {
        try {
            persistence.save(state)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NjLog.w(TAG, "The SIM bindings could not be stored. They stay in force until the app stops.", e)
        }
    }

    private fun publishLocked() {
        val out = LinkedHashMap<SimSlot, String>()
        for ((slot, hash) in state.bindings.entries.sortedBy { it.key.index }) if (hash != null) out[slot] = hash
        boundState.value = out
    }

    companion object {
        private const val TAG: String = "SimPolicyBinder"

        /** The most SIM slots that the binder follows. */
        const val MAX_SLOTS: Int = 8

        /** The most stored cards. The card seen longest ago goes first; a bound card never goes. */
        const val MAX_RECORDS: Int = 32

        private const val MAX_PENDING_REQUESTS: Int = 16

        /** The lower-case hex of a 16-byte hash. */
        val HASH_HEX: Regex = Regex("^[0-9a-f]{32}$")

        /** The lower-case hex of [hash], or null when it is absent or not 16 bytes. */
        internal fun hexOf(hash: IdHash?): String? {
            val bytes = hash?.value_ ?: return null
            if (bytes.size != HASH_BYTES) return null
            return bytes.hex()
        }

        private const val HASH_BYTES: Int = 16

        /** [records] cut to [MAX_RECORDS], dropping the cards seen longest ago that no slot holds. */
        internal fun prune(records: Map<String, SimPolicyRecord>, bindings: Map<SimSlot, String?>): Map<String, SimPolicyRecord> {
            if (records.size <= MAX_RECORDS) return records
            val bound = bindings.values.filterNotNull().toSet()
            val spare = records.filterKeys { it !in bound }.entries.sortedBy { it.value.lastSeenMs }
            val drop = spare.take(records.size - MAX_RECORDS).map { it.key }.toSet()
            return records.filterKeys { it !in drop }
        }
    }
}
