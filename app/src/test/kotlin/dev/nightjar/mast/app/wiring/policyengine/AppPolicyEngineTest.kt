package dev.nightjar.mast.app.wiring.policyengine

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.lockdown.session.LockdownOutcome
import dev.nightjar.mast.policy.lockdown.session.LockdownPreview
import dev.nightjar.mast.policy.lockdown.session.LockdownSimResult
import dev.nightjar.mast.policy.reconcile.diff.PassOutcome
import dev.nightjar.mast.policy.reconcile.diff.RunReport
import dev.nightjar.mast.policy.reconcile.diff.UserPassOutcomes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppPolicyEngineTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    private class FakeLockdowns : LockdownController {
        val starts = mutableListOf<Pair<SimSlot?, LockdownEnd>>()
        val stops = mutableListOf<SimSlot?>()
        var outcome: LockdownOutcome = LockdownOutcome.STARTED
        override val sessions: StateFlow<Map<SimSlot, ActiveLockdown>> = MutableStateFlow(emptyMap())
        override suspend fun preview(sim: SimSlot): LockdownPreview? = null
        override suspend fun start(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> {
            starts += sim to end
            return listOf(LockdownSimResult(SimSlot(0), outcome, null, emptyList(), reasonKey = "reason"))
        }
        override suspend fun startIfNone(sim: SimSlot?, end: LockdownEnd): List<LockdownSimResult> = start(sim, end)
        override suspend fun stop(sim: SimSlot?): List<LockdownSimResult> {
            stops += sim
            return listOf(LockdownSimResult(SimSlot(0), outcome, null, emptyList()))
        }
        override suspend fun placeExited(placeKey: String): List<LockdownSimResult> = emptyList()
    }

    private class Harness(slots: List<SimSlot>, scope: TestScope) {
        val outcomes = UserPassOutcomes()
        var onChange: () -> Unit = {}
        val states = MutableStateFlow<List<PolicyState>>(emptyList())
        val desired = mutableListOf<DesiredStateEntry>()
        val levels = mutableListOf<Pair<SimSlot, Level>>()
        val overrides = mutableListOf<Triple<SimSlot, String, String?>>()
        var refreshes = 0
        var refreshFails = false
        var refreshChanged: Set<SimSlot> = emptySet()
        val announced = mutableListOf<SimSlot>()
        var refusal: String? = null
        var userChanges = 0
        val lockdowns = FakeLockdowns()

        val engine = AppPolicyEngine(
            slots = slots,
            states = states,
            readDesired = { desired.toList() },
            writeLevel = { sim, level ->
                levels += sim to level
                states.value = states.value.filterNot { it.sim == sim } + PolicyState(sim, level, updatedMs = 10)
            },
            refresh = {
                refreshes++
                if (refreshFails) throw IllegalStateException("merge failed")
                refreshChanged
            },
            announce = { announced += it },
            writeOverride = { sim, featureId, value ->
                overrides += Triple(sim, featureId, value)
                refusal
            },
            lockdowns = { lockdowns },
            bindingLock = { Mutex() },
            scope = scope.backgroundScope,
            onUserChange = { userChanges++; onChange() },
            outcomes = outcomes,
        )
    }

    private fun TestScope.harness(slots: List<SimSlot> = listOf(sim0, sim1)) = Harness(slots, this)

    @Test
    fun `a device level goes to every SIM slot and merges again`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()

        h.engine.setLevel(SimSlot.DEVICE, Level.WATCH)

        assertThat(h.levels).containsExactly(sim0 to Level.WATCH, sim1 to Level.WATCH).inOrder()
        assertThat(h.refreshes).isEqualTo(1)
        assertThat(h.engine.level(SimSlot.DEVICE).value.level).isEqualTo(Level.WATCH)
    }

    @Test
    fun `a level change asks for a pass only for the SIMs whose merge committed nothing`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()
        // The merge committed new entries for SIM 0 (its commit published the event); SIM 1 kept its entries.
        h.refreshChanged = setOf(sim0)

        h.engine.setLevel(SimSlot.DEVICE, Level.WATCH)

        assertThat(h.announced).containsExactly(sim1)
    }

    @Test
    fun `a failed merge after a level change still asks for a pass of every target SIM`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()
        h.refreshFails = true

        h.engine.setLevel(SimSlot.DEVICE, Level.WATCH)

        assertThat(h.announced).containsExactly(sim0, sim1).inOrder()
    }

    @Test
    fun `a pass that the level change starts keeps its outcome`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()
        h.onChange = {
            h.outcomes.record(RunReport(sim0, emptyList(), emptyMap(), emptyMap(), emptyList(), userChange = true))
        }

        h.engine.setLevel(SimSlot.DEVICE, Level.WATCH)

        assertThat(h.engine.passOutcome.value).isEqualTo(PassOutcome.APPLIED)
    }

    @Test
    fun `an earlier outcome is cleared when a new level change starts`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()
        h.outcomes.record(RunReport(sim0, emptyList(), emptyMap(), emptyMap(), emptyList(), userChange = true))
        assertThat(h.engine.passOutcome.value).isEqualTo(PassOutcome.APPLIED)

        h.engine.setLevel(SimSlot.DEVICE, Level.WATCH)

        assertThat(h.engine.passOutcome.value).isNull()
    }

    @Test
    fun `each change of the user tells the pause first`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()

        h.engine.setLevel(SimSlot.DEVICE, Level.WATCH)
        h.engine.setOverride(SimSlot.DEVICE, "block_2g", "on")
        h.engine.lockdown(sim0, LockdownEnd.UNTIL_STOPPED)

        assertThat(h.userChanges).isEqualTo(3)
    }

    @Test
    fun `a SIM level goes to that SIM only`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()

        h.engine.setLevel(sim1, Level.LOCKDOWN)

        assertThat(h.levels).containsExactly(sim1 to Level.LOCKDOWN)
        assertThat(h.engine.level(sim1).value.level).isEqualTo(Level.LOCKDOWN)
        assertThat(h.engine.level(sim0).value.level).isEqualTo(Level.GUARD)
    }

    @Test
    fun `a failed merge keeps the stored level and does not throw`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()
        h.refreshFails = true

        h.engine.setLevel(SimSlot.DEVICE, Level.WATCH)

        assertThat(h.levels).hasSize(2)
    }

    @Test
    fun `the level view follows the store and the device view shows any lockdown`() =
        runTest(UnconfinedTestDispatcher()) {
            val h = harness()
            h.engine.level(SimSlot.DEVICE).test {
                assertThat(awaitItem().level).isEqualTo(Level.GUARD)
                val lock = ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startedMs = 5)
                h.states.value = listOf(
                    PolicyState(sim0, Level.WATCH, updatedMs = 1),
                    PolicyState(sim1, Level.GUARD, lock, 7),
                )
                val device = awaitItem()
                assertThat(device.sim).isEqualTo(SimSlot.DEVICE)
                assertThat(device.level).isEqualTo(Level.WATCH)
                assertThat(device.lockdown).isEqualTo(lock)
                assertThat(device.effectiveLevel).isEqualTo(Level.LOCKDOWN)
                assertThat(device.updatedMs).isEqualTo(7)
            }
        }

    @Test
    fun `desired values are read again at each state change`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()
        h.engine.desired.test {
            assertThat(awaitItem()).isEmpty()
            h.desired += DesiredStateEntry(sim0, "block_2g", "on", "preset", 1)
            h.states.value = listOf(PolicyState(sim0, Level.GUARD, updatedMs = 2))
            assertThat(awaitItem().single().featureId).isEqualTo("block_2g")
        }
    }

    @Test
    fun `an override is stored, and a refused one throws with its reason`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()

        h.engine.setOverride(SimSlot.DEVICE, "block_2g", "on")
        h.engine.setOverride(SimSlot.DEVICE, "block_2g", null)
        h.refusal = "shield_install_level"
        val refused = runCatching { h.engine.setOverride(sim0, "block_2g", "on") }.exceptionOrNull()

        assertThat(h.overrides).containsExactly(
            Triple(SimSlot.DEVICE, "block_2g", "on"),
            Triple(SimSlot.DEVICE, "block_2g", null),
            Triple(sim0, "block_2g", "on"),
        ).inOrder()
        assertThat((refused as OverrideRefusedException).reasonKey).isEqualTo("shield_install_level")
    }

    @Test
    fun `a malformed value is refused before the store`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()

        val error = runCatching { h.engine.setOverride(sim0, "block_2g", "On Now") }.exceptionOrNull()

        assertThat(error).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(h.overrides).isEmpty()
    }

    @Test
    fun `lockdown goes to the controller and a change saved nowhere throws`() = runTest(UnconfinedTestDispatcher()) {
        val h = harness()

        h.engine.lockdown(sim1, LockdownEnd.ONE_HOUR)
        h.engine.endLockdown()
        h.lockdowns.outcome = LockdownOutcome.NOT_SAVED
        val error = runCatching { h.engine.lockdown(null, LockdownEnd.UNTIL_STOPPED) }.exceptionOrNull()

        assertThat(h.lockdowns.starts.first()).isEqualTo(sim1 to LockdownEnd.ONE_HOUR)
        assertThat(h.lockdowns.stops).containsExactly(null)
        assertThat((error as LockdownNotSavedException).reasonKey).isEqualTo("reason")
    }
}
