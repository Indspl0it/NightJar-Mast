package dev.nightjar.mast.app.wiring.lockdown

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.alarm.FakeDeadlineAlarm
import dev.nightjar.mast.app.wiring.policy3.MemoryBus
import dev.nightjar.mast.app.wiring.policy3.MemoryPolicyStore
import dev.nightjar.mast.app.wiring.policy3.testClock
import dev.nightjar.mast.app.wiring.policy5.SimLaneRunner
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyMergeInputsSource
import dev.nightjar.mast.policy.lockdown.session.LockdownOutcome
import dev.nightjar.mast.policy.lockdown.session.LockdownRunner
import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.Preset
import dev.nightjar.mast.policy.model.PresetEntry
import dev.nightjar.mast.policy.model.PresetSet
import dev.nightjar.mast.policy.reconcile.schedule.SimRoster
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LockdownWiringTest {
    private val slot0 = SimSlot(0)
    private val slot1 = SimSlot(1)
    private val key = "block_2g"

    private fun entry(value: FeatureValue) =
        PresetEntry(key = key, value = value, capabilities = emptySet(), minInstallLevel = InstallLevel.L1)

    private val presets = PresetSet(
        watch = Preset(Level.WATCH, listOf(entry(FeatureValue.Off))),
        guard = Preset(Level.GUARD, listOf(entry(FeatureValue.Off))),
        lockdown = Preset(Level.LOCKDOWN, listOf(entry(FeatureValue.On))),
    )

    private val noDescriptors = object : FeatureDescriptorSource {
        override suspend fun descriptors(): List<FeatureDescriptor> = emptyList()
    }

    private fun inputsOf(clock: PolicyClock, sims: List<SimSlot>) =
        PolicyMergeInputsSource {
            sims.map { sim ->
                MergeInputs(
                    sim = sim,
                    level = Level.GUARD,
                    installLevels = setOf(InstallLevel.L1),
                    nowMs = clock.wallMs(),
                )
            }
        }

    private class Rig(
        val store: MemoryPolicyStore,
        val repository: PolicyStateRepository,
        val bound: MutableStateFlow<List<SimSlot>>,
        val lock: Mutex,
        val controller: SerializedLockdownController,
        val alarm: FakeDeadlineAlarm,
        val runs: MutableList<SimSlot>,
    )

    private fun TestScope.rig(bound: List<SimSlot> = listOf(slot0), gate: CompletableDeferred<Unit>? = null): Rig {
        val clock = testClock()
        val store = MemoryPolicyStore()
        val repository = PolicyStateRepository(store, MemoryBus(), clock)
        val boundFlow = MutableStateFlow(bound)
        val runs = mutableListOf<SimSlot>()
        val runner = LockdownRunner { sim ->
            runs += sim
            gate?.await()
            SimLaneRunner.emptyReport(sim)
        }
        val port = AppLockdownPolicyPort({ presets }, inputsOf(clock, listOf(slot0, slot1)))
        val manager = LockdownWiringModule.sessionManager(
            repository = repository,
            port = port,
            descriptors = noDescriptors,
            runner = runner,
            binder = SimRoster { boundFlow.value + SimSlot.DEVICE },
            clock = clock,
        )
        val lock = Mutex()
        val alarm = FakeDeadlineAlarm()
        val controller = SerializedLockdownController(manager, lock, clock::wallMs, alarm)
        return Rig(store, repository, boundFlow, lock, controller, alarm, runs)
    }

    @Test
    fun `the port gives the SIM's merge inputs and refuses unknown data`() = runTest {
        val clock = testClock()
        val port = AppLockdownPolicyPort({ presets }, inputsOf(clock, listOf(slot0)))
        val inputs = port.inputs(slot0, 42L)
        assertThat(inputs.sim).isEqualTo(slot0)
        assertThat(inputs.nowMs).isEqualTo(42L)

        // A SIM without merge inputs, and missing presets, are errors: never an empty change.
        val noInputs = runCatching { port.inputs(slot1, 1L) }.exceptionOrNull()
        assertThat(noInputs).isInstanceOf(IllegalStateException::class.java)
        val noPresets = AppLockdownPolicyPort({ null }, inputsOf(clock, listOf(slot0)))
        assertThat(runCatching { noPresets.presets() }.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
        assertThat(port.currentPlaceKey()).isNull()
    }

    @Test
    fun `a Lockdown start waits while a SIM binding change holds the lock`() = runTest {
        val rig = rig()
        rig.lock.lock()
        val started = async { rig.controller.start(slot0, LockdownEnd.UNTIL_STOPPED) }
        runCurrent()
        assertThat(started.isCompleted).isFalse()
        assertThat(rig.repository.load(slot0).lockdown).isNull()
        rig.lock.unlock()
        val results = started.await()
        assertThat(results.single().outcome).isEqualTo(LockdownOutcome.STARTED)
        assertThat(rig.runs).containsExactly(slot0)
        assertThat(rig.controller.sessions.value.keys).containsExactly(slot0)
    }

    @Test
    fun `the binding lock is free while the pass of a started Lockdown runs`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val rig = rig(gate = gate)

        val started = async { rig.controller.start(slot0, LockdownEnd.UNTIL_STOPPED) }
        runCurrent()

        // The change is saved and published, and its pass is open.
        assertThat(rig.runs).containsExactly(slot0)
        assertThat(rig.controller.sessions.value.keys).containsExactly(slot0)
        assertThat(started.isCompleted).isFalse()
        // A level change or a card change takes the lock now: it does not wait for the pass.
        assertThat(rig.lock.tryLock()).isTrue()
        rig.lock.unlock()

        gate.complete(Unit)
        assertThat(started.await().single().outcome).isEqualTo(LockdownOutcome.STARTED)
    }

    @Test
    fun `a stored policy without a Lockdown clears the session and cancels its end alarm`() = runTest {
        val rig = rig()
        val stored = MutableStateFlow(0)
        rig.controller.start(backgroundScope, MutableStateFlow<Any?>(Unit), stored)
        runCurrent()
        rig.controller.start(slot0, LockdownEnd.ONE_HOUR)
        runCurrent()
        assertThat(rig.alarm.armed.last()).isNotNull()

        // Restore everything clears the stored Lockdown without the controller.
        rig.repository.commit(PolicyState(slot0, Level.WATCH, null, 0L), emptyList())
        stored.value = 1
        runCurrent()

        assertThat(rig.controller.sessions.value).isEmpty()
        assertThat(rig.alarm.armed.last()).isNull()
    }

    @Test
    fun `a start only if none is active waits for the binding lock and keeps a manual Lockdown`() = runTest {
        val rig = rig()
        rig.controller.start(slot0, LockdownEnd.UNTIL_STOPPED)
        rig.lock.lock()
        val automatic = async { rig.controller.startIfNone(slot0, LockdownEnd.ONE_HOUR) }
        runCurrent()
        assertThat(automatic.isCompleted).isFalse()
        rig.lock.unlock()

        assertThat(automatic.await().single().outcome).isEqualTo(LockdownOutcome.ALREADY_ACTIVE)
        assertThat(rig.controller.sessions.value[slot0]?.end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
        assertThat(rig.repository.load(slot0).lockdown?.end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
    }

    @Test
    fun `a Here Lockdown without a known place runs until it is stopped`() = runTest {
        val rig = rig()
        rig.controller.start(slot0, LockdownEnd.HERE)
        assertThat(rig.controller.sessions.value[slot0]?.end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
    }

    @Test
    fun `the sessions follow the bound cards and a card that left loses its session`() = runTest {
        val rig = rig(bound = listOf(slot1))
        rig.repository.commit(
            PolicyState(slot1, Level.GUARD, ActiveLockdown(LockdownEnd.UNTIL_STOPPED, 1L), updatedMs = 1L),
            emptyList(),
        )
        val bindings = MutableStateFlow<Any?>(rig.bound.value)
        rig.controller.start(backgroundScope, bindings)
        runCurrent()
        assertThat(rig.controller.sessions.value.keys).containsExactly(slot1)

        // The binder clears the slot of the card that left, then the bound cards change.
        rig.repository.commit(PolicyState(slot1, Level.GUARD, lockdown = null, updatedMs = 2L), emptyList())
        rig.bound.value = emptyList()
        bindings.value = emptyList<SimSlot>()
        runCurrent()
        assertThat(rig.controller.sessions.value).isEmpty()
    }

    @Test
    fun `a one hour Lockdown ends at its end time under the lock`() = runTest {
        val rig = rig()
        rig.controller.start(backgroundScope, MutableStateFlow<Any?>(Unit))
        runCurrent()
        rig.controller.start(slot0, LockdownEnd.ONE_HOUR)
        runCurrent()
        assertThat(rig.controller.sessions.value.keys).containsExactly(slot0)
        // One alarm is armed at the end time, and no timer re-checks it.
        assertThat(rig.alarm.armed.filterNotNull()).hasSize(1)
        advanceTimeBy(ONE_HOUR_MS + 1_000L)
        runCurrent()
        assertThat(rig.controller.sessions.value.keys).containsExactly(slot0)
        assertThat(rig.alarm.armed.filterNotNull()).hasSize(1)

        // While a binding change holds the lock, the expiry waits for it.
        rig.lock.lock()
        rig.alarm.fire()
        runCurrent()
        assertThat(rig.controller.sessions.value.keys).containsExactly(slot0)
        rig.lock.unlock()
        runCurrent()
        assertThat(rig.controller.sessions.value).isEmpty()
        assertThat(rig.repository.load(slot0).lockdown).isNull()
    }

    /**
     * Android ended the process during a "1 hour" Lockdown. The end alarm starts a new process,
     * whose controller has no session in memory and no running expiry loop. The alarm work reads
     * the stored session and ends it on time.
     */
    @Test
    fun `the end alarm ends a one hour Lockdown in a new process`() = runTest {
        val old = rig()
        old.controller.start(slot0, LockdownEnd.ONE_HOUR)
        assertThat(old.repository.load(slot0).lockdown).isNotNull()

        // The new process: a new manager and controller over the same stored state.
        val clock = testClock()
        val manager = LockdownWiringModule.sessionManager(
            repository = old.repository,
            port = AppLockdownPolicyPort({ presets }, inputsOf(clock, listOf(slot0, slot1))),
            descriptors = noDescriptors,
            runner = LockdownRunner { sim -> SimLaneRunner.emptyReport(sim) },
            binder = SimRoster { listOf(slot0, SimSlot.DEVICE) },
            clock = clock,
        )
        val fresh = SerializedLockdownController(manager, Mutex(), clock::wallMs, FakeDeadlineAlarm())
        assertThat(fresh.sessions.value).isEmpty()

        // Before the end time the alarm work ends nothing.
        assertThat(fresh.endDueAtAlarm()).isFalse()
        assertThat(fresh.sessions.value.keys).containsExactly(slot0)

        advanceTimeBy(ONE_HOUR_MS + 1_000L)
        assertThat(fresh.endDueAtAlarm()).isTrue()
        assertThat(fresh.sessions.value).isEmpty()
        assertThat(old.repository.load(slot0).lockdown).isNull()
    }

    @Test
    fun `restore everything also reaches a slot that is no longer bound`() = runTest {
        val rig = rig(bound = listOf(slot0, slot1))
        rig.controller.start(null, LockdownEnd.UNTIL_STOPPED)
        assertThat(rig.controller.sessions.value.keys).containsExactly(slot0, slot1)
        rig.bound.value = listOf(slot0)
        val stopped = rig.controller.stop(null)
        assertThat(stopped.map { it.sim to it.outcome }).containsExactly(
            slot0 to LockdownOutcome.STOPPED,
            slot1 to LockdownOutcome.STOPPED,
        )
        assertThat(rig.controller.sessions.value).isEmpty()
    }

    private companion object {
        const val ONE_HOUR_MS: Long = 60L * 60L * 1_000L
    }
}
