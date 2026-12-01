package dev.nightjar.mast.app.wiring.policy5

import dev.nightjar.mast.app.wiring.policy3.MemoryBus
import dev.nightjar.mast.app.wiring.policy3.MemoryPolicyStore
import dev.nightjar.mast.app.wiring.policy3.testClock
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.reconcile.diff.RunReport
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import dev.nightjar.mast.policy.shields.OverrideMap
import dev.nightjar.mast.policy.shields.OverridePersistence
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import dev.nightjar.mast.policy.sim.SimBindingPersistence
import dev.nightjar.mast.policy.sim.SimBindingState
import dev.nightjar.mast.policy.sim.SimPolicyBinder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import nightjar.contract.v1.IdHash
import okio.ByteString.Companion.toByteString

/** Overrides in memory. */
internal class MemoryOverrides : OverridePersistence {
    var stored: OverrideMap = emptyMap()

    override suspend fun load(): OverrideMap = stored

    override suspend fun save(overrides: OverrideMap) {
        stored = overrides
    }
}

/** SIM bindings in memory. */
internal class MemoryBindings(var stored: SimBindingState? = null) : SimBindingPersistence {
    override suspend fun load(): SimBindingState? = stored

    override suspend fun save(state: SimBindingState) {
        stored = state
    }
}

/** A synthetic 16-byte card hash: every byte is [fill]. */
internal fun cardHash(fill: Int): IdHash = IdHash(value_ = ByteArray(16) { fill.toByte() }.toByteString())

/** The hex of [cardHash] with [fill]. */
internal fun cardHex(fill: Int): String = "%02x".format(fill).repeat(16)

internal fun present(slot: Int, fill: Int) =
    SimInfo(SimSlot(slot), present = true, iccidHash = cardHash(fill), imsiHash = null, esim = false)

internal fun empty(slot: Int) =
    SimInfo(SimSlot(slot), present = false, iccidHash = null, imsiHash = null, esim = false)

/** The feature that the rig's merge writes: its value is the level of the slot. */
internal const val LEVEL_FEATURE: String = "level_marker"

/**
 * A binder, coordinator and lane runner over memory stores. The rig's merge writes one desired
 * entry per bound slot whose value is the slot's level, so a pass shows which card's policy it
 * saw. The reconcile step records the desired value of the slot at the time of the pass.
 */
internal class SimBindingRig(scope: TestScope) {
    val store = MemoryPolicyStore()
    val clock = scope.testClock()
    val repository = PolicyStateRepository(store, MemoryBus(), clock)
    val overrides = ShieldOverrideStore(MemoryOverrides())
    val bindings = MemoryBindings()
    val slots = MutableStateFlow<List<SimInfo>>(emptyList())
    val binder = SimPolicyBinder(slots, repository, overrides, bindings, clock)

    /** Runs inside the merge, after the binder write. A test uses it to try a pass mid-change. */
    var duringRefresh: suspend () -> Unit = {}
    var refreshes = 0

    val coordinator = SimBindingCoordinator(binder, { slots.value }) {
        refreshes++
        duringRefresh()
        merge()
    }

    /** (slot, desired level value at the pass). */
    val passes = mutableListOf<Pair<SimSlot, String?>>()

    val lanes = SimLaneRunner(reconcile = { sim, causes -> pass(sim, causes) }, mayPlan = coordinator::mayPlan)

    /** Writes the level marker entry for every bound slot. */
    suspend fun merge() {
        for (slot in binder.bound.value.keys) {
            val state = repository.load(slot)
            val entry = DesiredStateEntry(slot, LEVEL_FEATURE, state.level.key, "preset", clock.wallMs())
            repository.commit(state, listOf(entry))
        }
    }

    /** Sets the level of [slot] and merges, as the user would. */
    suspend fun setLevel(slot: SimSlot, level: Level) {
        repository.commit(repository.load(slot).copy(level = level), emptyList())
        merge()
    }

    suspend fun desiredLevel(slot: SimSlot): String? =
        repository.desired(slot).firstOrNull { it.featureId == LEVEL_FEATURE }?.value

    private suspend fun pass(sim: SimSlot, causes: Set<TriggerCause>): RunReport {
        check(causes.isNotEmpty())
        passes += sim to desiredLevel(sim)
        return SimLaneRunner.emptyReport(sim)
    }
}
