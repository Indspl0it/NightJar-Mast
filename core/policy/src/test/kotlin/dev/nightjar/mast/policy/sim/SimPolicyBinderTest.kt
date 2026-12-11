package dev.nightjar.mast.policy.sim

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.fakes.store.FakePolicyStateStore
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import dev.nightjar.mast.policy.shields.OverrideMap
import dev.nightjar.mast.policy.shields.OverridePersistence
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.IdHash
import okio.ByteString.Companion.decodeHex
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SimPolicyBinderTest {

    private val slot0 = SimSlot(0)
    private val slot1 = SimSlot(1)
    private val now = 1_700_000_000_000L

    // Synthetic card hashes only.
    private val cardA = "a".repeat(32)
    private val cardB = "b".repeat(32)
    private val cardC = "c".repeat(32)

    private class MemoryOverrides(var stored: OverrideMap = emptyMap()) : OverridePersistence {
        override suspend fun load(): OverrideMap = stored

        override suspend fun save(overrides: OverrideMap) {
            stored = overrides
        }
    }

    private class MemoryBindings(var stored: SimBindingState? = null, var fail: Boolean = false) : SimBindingPersistence {
        var saves = 0

        override suspend fun load(): SimBindingState? = stored

        override suspend fun save(state: SimBindingState) {
            if (fail) throw IOException("disk full")
            saves++
            stored = state
        }
    }

    /** A store whose writes fail while [failWrites] is true. */
    private class FlakyStore(private val inner: FakePolicyStateStore = FakePolicyStateStore()) : PolicyStateStore {
        var failWrites = false

        override suspend fun get(sim: SimSlot): PolicyState? = inner.get(sim)

        override suspend fun put(state: PolicyState) {
            if (failWrites) throw IOException("disk full")
            inner.put(state)
        }

        override fun observe(): Flow<List<PolicyState>> = inner.observe()

        override suspend fun desired(): List<DesiredStateEntry> = inner.desired()

        override suspend fun replaceDesired(entries: List<DesiredStateEntry>) {
            if (failWrites) throw IOException("disk full")
            inner.replaceDesired(entries)
        }
    }

    private inner class Setup(scope: TestScope, stored: SimBindingState? = null) {
        val store = FlakyStore()
        val clock = object : PolicyClock {
            override fun wallMs(): Long = now
            override fun elapsedNs(): Long = 1_000L
        }
        val repository = PolicyStateRepository(store, FakeEventBus(), clock)
        val overridePersistence = MemoryOverrides()
        val overrides = ShieldOverrideStore(overridePersistence)
        val bindings = MemoryBindings(stored)
        val slots = MutableStateFlow<List<SimInfo>>(emptyList())
        val binder = SimPolicyBinder(slots, repository, overrides, bindings, clock)
        val triggers = mutableListOf<ReconcileTrigger>()

        init {
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { binder.triggers().toList(triggers) }
        }

        suspend fun seed(slot: SimSlot, level: Level, lockdown: ActiveLockdown? = null, desired: Map<String, String> = mapOf("block_2g" to "on")) {
            repository.commit(
                PolicyState(slot, level, lockdown, now - 1_000L),
                desired.map { DesiredStateEntry(slot, it.key, it.value, "preset", now - 1_000L) },
            )
        }

        suspend fun desired(slot: SimSlot): List<DesiredStateEntry> = repository.desired(slot)
    }

    private fun card(slot: SimSlot, hex: String) = SimInfo(slot, present = true, iccidHash = IdHash(value_ = hex.decodeHex()), imsiHash = null, esim = false)

    private fun empty(slot: SimSlot) = SimInfo(slot, present = false, iccidHash = null, imsiHash = null, esim = false)

    private fun state(bindings: Map<SimSlot, String?>, vararg records: Pair<String, SimPolicyRecord>) =
        SimBindingState(bindings, records.toMap())

    private fun record(level: Level, overrides: Map<String, FeatureValue> = emptyMap()) = SimPolicyRecord(level, overrides, now - 10_000L)

    @Test
    fun aNewCardInSlotTwoGetsGuardWithNoOverridesAndOneReconcileForThatSlot() = runTest {
        val setup = Setup(this, state(mapOf(slot0 to cardA, slot1 to cardB), cardA to record(Level.WATCH), cardB to record(Level.LOCKDOWN)))
        setup.seed(slot0, Level.WATCH)
        setup.seed(slot1, Level.LOCKDOWN, ActiveLockdown(LockdownEnd.UNTIL_STOPPED, now - 1_000L))
        setup.overrides.set(slot1, "block_3g", FeatureValue.On)

        val results = setup.binder.apply(listOf(card(slot0, cardA), card(slot1, cardC)))

        assertThat(results).containsExactly(SimBindingResult(slot1, SimBindingChange.NEW_SIM, saved = true))
        val stored = setup.store.get(slot1)!!
        assertThat(stored.level).isEqualTo(Level.GUARD)
        assertThat(stored.lockdown).isNull()
        assertThat(setup.overrides.forSim(slot1)).isEmpty()
        assertThat(setup.desired(slot1)).isEmpty()
        assertThat(setup.triggers).containsExactly(ReconcileTrigger(TriggerCause.SIM_CHANGED, slot1))
        // Slot 1 is untouched.
        assertThat(setup.store.get(slot0)!!.level).isEqualTo(Level.WATCH)
        assertThat(setup.desired(slot0)).hasSize(1)
        // The card that left keeps its policy for when it comes back.
        assertThat(setup.bindings.stored!!.records.getValue(cardB).level).isEqualTo(Level.LOCKDOWN)
        assertThat(setup.bindings.stored!!.records.getValue(cardB).overrides).containsExactly("block_3g", FeatureValue.On)
        assertThat(setup.bindings.stored!!.bindings[slot1]).isEqualTo(cardC)
    }

    @Test
    fun aKnownCardInAnotherSlotBringsItsLevelAndOverrides() = runTest {
        val setup = Setup(this, state(mapOf(slot0 to cardA, slot1 to null), cardA to record(Level.GUARD)))
        setup.seed(slot0, Level.WATCH)
        setup.overrides.set(slot0, "block_2g", FeatureValue.Off)

        val results = setup.binder.apply(listOf(empty(slot0), card(slot1, cardA)))

        assertThat(results).containsExactly(
            SimBindingResult(slot0, SimBindingChange.REMOVED, saved = true),
            SimBindingResult(slot1, SimBindingChange.KNOWN_SIM, saved = true),
        ).inOrder()
        assertThat(setup.store.get(slot1)!!.level).isEqualTo(Level.WATCH)
        assertThat(setup.overrides.forSim(slot1)).containsExactly("block_2g", FeatureValue.Off)
        assertThat(setup.overrides.forSim(slot0)).isEmpty()
        assertThat(setup.triggers).containsExactly(ReconcileTrigger(TriggerCause.SIM_CHANGED, slot1))
    }

    @Test
    fun aRemovedCardLeavesNoPlanForTheEmptySlot() = runTest {
        val setup = Setup(this, state(mapOf(slot0 to cardA), cardA to record(Level.GUARD)))
        setup.seed(slot0, Level.WATCH, desired = mapOf("block_2g" to "on", "block_3g" to "on"))

        val results = setup.binder.apply(listOf(empty(slot0)))

        assertThat(results).containsExactly(SimBindingResult(slot0, SimBindingChange.REMOVED, saved = true))
        assertThat(setup.desired(slot0)).isEmpty()
        assertThat(setup.binder.isBound(slot0)).isFalse()
        assertThat(setup.binder.sims()).containsExactly(SimSlot.DEVICE)
        assertThat(setup.triggers).isEmpty()
        assertThat(setup.bindings.stored!!.bindings).containsExactly(slot0, null)
        assertThat(setup.bindings.stored!!.records.getValue(cardA).level).isEqualTo(Level.WATCH)
        // The level row of the empty slot stays, so nothing is lost if the same card returns.
        assertThat(setup.store.get(slot0)!!.level).isEqualTo(Level.WATCH)
    }

    @Test
    fun aSlotThatTheProviderNoLongerListsCountsAsEmpty() = runTest {
        val setup = Setup(this, state(mapOf(slot0 to cardA, slot1 to cardB), cardA to record(Level.GUARD), cardB to record(Level.GUARD)))

        val results = setup.binder.apply(listOf(card(slot0, cardA)))

        assertThat(results).containsExactly(SimBindingResult(slot1, SimBindingChange.REMOVED, saved = true))
        assertThat(setup.binder.sims()).containsExactly(slot0, SimSlot.DEVICE).inOrder()
    }

    @Test
    fun swappingTwoCardsKeepsEachCardsPolicy() = runTest {
        val setup = Setup(this, state(mapOf(slot0 to cardA, slot1 to cardB), cardA to record(Level.GUARD), cardB to record(Level.GUARD)))
        setup.seed(slot0, Level.WATCH)
        setup.seed(slot1, Level.GUARD)
        setup.overrides.set(slot1, "block_3g", FeatureValue.On)

        setup.binder.apply(listOf(card(slot0, cardB), card(slot1, cardA)))

        assertThat(setup.store.get(slot0)!!.level).isEqualTo(Level.GUARD)
        assertThat(setup.overrides.forSim(slot0)).containsExactly("block_3g", FeatureValue.On)
        assertThat(setup.store.get(slot1)!!.level).isEqualTo(Level.WATCH)
        assertThat(setup.overrides.forSim(slot1)).isEmpty()
        assertThat(setup.triggers.map { it.sim }).containsExactly(slot0, slot1)
    }

    @Test
    fun aReturningCardStartsWithoutLockdown() = runTest {
        val setup = Setup(this, state(mapOf(slot0 to cardA), cardA to record(Level.GUARD)))
        setup.seed(slot0, Level.GUARD, ActiveLockdown(LockdownEnd.UNTIL_STOPPED, now - 1_000L))
        setup.binder.apply(listOf(empty(slot0)))

        val results = setup.binder.apply(listOf(card(slot0, cardA)))

        assertThat(results.single().change).isEqualTo(SimBindingChange.KNOWN_SIM)
        assertThat(setup.store.get(slot0)!!.level).isEqualTo(Level.GUARD)
        assertThat(setup.store.get(slot0)!!.lockdown).isNull()
    }

    @Test
    fun theFirstStartAdoptsTheCardsAndKeepsTheirPolicy() = runTest {
        val setup = Setup(this, stored = null)
        setup.seed(slot0, Level.WATCH)

        val results = setup.binder.apply(listOf(card(slot0, cardA), empty(slot1)))

        assertThat(results).containsExactly(
            SimBindingResult(slot0, SimBindingChange.ADOPTED, saved = true),
            SimBindingResult(slot1, SimBindingChange.REMOVED, saved = true),
        ).inOrder()
        assertThat(setup.store.get(slot0)!!.level).isEqualTo(Level.WATCH)
        assertThat(setup.desired(slot0)).hasSize(1)
        assertThat(setup.triggers).isEmpty()
        assertThat(setup.bindings.stored!!.records.getValue(cardA).level).isEqualTo(Level.WATCH)
        assertThat(setup.binder.isBound(slot0)).isTrue()
    }

    @Test
    fun aCardWithoutAReadableHashChangesNothing() = runTest {
        val setup = Setup(this, state(mapOf(slot0 to cardA), cardA to record(Level.WATCH)))
        setup.seed(slot0, Level.WATCH)
        val noHash = SimInfo(slot0, present = true, iccidHash = null, imsiHash = null, esim = false)
        val shortHash = SimInfo(slot0, present = true, iccidHash = IdHash(value_ = "abcd".decodeHex()), imsiHash = null, esim = false)

        assertThat(setup.binder.apply(listOf(noHash))).isEmpty()
        assertThat(setup.binder.apply(listOf(shortHash))).isEmpty()
        assertThat(setup.binder.isBound(slot0)).isTrue()
        assertThat(setup.desired(slot0)).hasSize(1)
    }

    @Test
    fun theSameCardInTwoSlotsBindsOnlyTheLowerSlot() = runTest {
        val setup = Setup(this, state(mapOf(slot0 to null, slot1 to null)))

        val results = setup.binder.apply(listOf(card(slot1, cardA), card(slot0, cardA)))

        assertThat(results).containsExactly(SimBindingResult(slot0, SimBindingChange.NEW_SIM, saved = true))
        assertThat(setup.binder.isBound(slot1)).isFalse()
    }

    @Test
    fun theSameListTwiceChangesNothingTheSecondTime() = runTest {
        val setup = Setup(this, state(mapOf(slot0 to null)))
        setup.binder.apply(listOf(card(slot0, cardA)))

        assertThat(setup.binder.apply(listOf(card(slot0, cardA)))).isEmpty()
        assertThat(setup.triggers).hasSize(1)
    }

    @Test
    fun aStoreFailureRequestsNoReconcile() = runTest {
        val setup = Setup(this, state(mapOf(slot0 to null)))
        setup.store.failWrites = true

        val results = setup.binder.apply(listOf(card(slot0, cardA)))

        assertThat(results).containsExactly(SimBindingResult(slot0, SimBindingChange.NEW_SIM, saved = false))
        assertThat(setup.triggers).isEmpty()
    }

    @Test
    fun aBindingStoreFailureKeepsTheBindingsInForce() = runTest {
        val setup = Setup(this, state(mapOf(slot0 to null)))
        setup.bindings.fail = true

        setup.binder.apply(listOf(card(slot0, cardA)))

        assertThat(setup.binder.isBound(slot0)).isTrue()
    }

    @Test
    fun theDeviceSlotIsIgnored() = runTest {
        val setup = Setup(this, state(emptyMap()))

        val results = setup.binder.apply(listOf(SimInfo(SimSlot.DEVICE, present = true, iccidHash = null, imsiHash = null, esim = false)))

        assertThat(results).isEmpty()
    }

    @Test
    fun pruneDropsTheOldestSpareCardsAndNeverABoundCard() {
        val records = (0 until SimPolicyBinder.MAX_RECORDS + 2).associate { index ->
            "%032x".format(index) to SimPolicyRecord(Level.GUARD, emptyMap(), lastSeenMs = index.toLong())
        }
        val boundOldest = "%032x".format(0)

        val pruned = SimPolicyBinder.prune(records, mapOf(slot0 to boundOldest))

        assertThat(pruned).hasSize(SimPolicyBinder.MAX_RECORDS)
        assertThat(pruned).containsKey(boundOldest)
        assertThat(pruned).doesNotContainKey("%032x".format(1))
        assertThat(pruned).doesNotContainKey("%032x".format(2))
    }

    @Test
    fun theHashHexNeedsSixteenBytes() {
        assertThat(SimPolicyBinder.hexOf(IdHash(value_ = cardA.decodeHex()))).isEqualTo(cardA)
        assertThat(SimPolicyBinder.hexOf(IdHash(value_ = "ab".decodeHex()))).isNull()
        assertThat(SimPolicyBinder.hexOf(null)).isNull()
    }
}
