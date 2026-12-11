package dev.nightjar.mast.enforcement.actions.radio_kill_switch

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.support.InMemoryActionMemoryStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RadioKillSwitchActionTest {
    private val target = Target(RadioKillSwitchAction.ID, SimSlot.DEVICE)
    private val on = RadioKillSwitchAction.ON
    private val off = RadioKillSwitchAction.OFF

    private class FakeAirplane(var on: Boolean? = false) : AirplaneModePort {
        val sets = mutableListOf<Boolean>()
        var result: ControlResult = ControlResult.Done(null)
        var ignore = false
        var unreadableUntilSet = false

        override suspend fun isOn(): Boolean? = if (unreadableUntilSet) null else on

        override suspend fun set(on: Boolean): ControlResult {
            sets += on
            unreadableUntilSet = false
            if (result is ControlResult.Done && !ignore) this.on = on
            return result
        }
    }

    private fun memory() = InMemoryActionMemoryStore(KillSwitchMemory())

    private fun plan(from: String, to: String) = Plan(target, from, false, to, RadioKillSwitchAction.MECHANISM)

    private fun record(txn: Long, prev: String, new: String) = JournalRecord(
        txnId = TxnId(txn),
        featureId = RadioKillSwitchAction.ID,
        actionId = RadioKillSwitchAction.ID,
        mechanism = RadioKillSwitchAction.MECHANISM,
        target = "radio_kill_switch/device",
        sim = SimSlot.DEVICE,
        prevValue = prev,
        newValue = new,
        state = JournalState.COMMITTED,
        committedMs = 2_000L,
        trigger = "reaction",
        begunMs = 1_000,
    )

    @Test
    fun `only on and off are encoded`() {
        assertThat(RadioKillSwitchAction.encode("on")).isEqualTo(on)
        assertThat(RadioKillSwitchAction.encode("off")).isEqualTo(off)
        assertThat(RadioKillSwitchAction.encode("auto:likely_attack")).isNull()
        assertThat(RadioKillSwitchAction.encode("suggest")).isNull()
    }

    @Test
    fun `turning it on stores the earlier mode, sets airplane mode and reads it back`() = runTest {
        val airplane = FakeAirplane(on = false)
        val store = memory()
        val action = RadioKillSwitchAction(airplane, store)

        val change = (action.plan(DesiredState(target, on, "test"), action.observe(target)) as PlanOutcome.Change).plan
        assertThat(action.apply(change, TxnId(1))).isEqualTo(ApplyResult.Applied(on))
        assertThat(action.verify(change)).isInstanceOf(VerifyResult.Verified::class.java)
        assertThat(airplane.sets).containsExactly(true)
        assertThat(store.state?.stock).isEqualTo(false)
    }

    @Test
    fun `turning it off puts the stored airplane mode back`() = runTest {
        val airplane = FakeAirplane(on = false)
        val action = RadioKillSwitchAction(airplane, memory())
        action.apply(plan(off, on), TxnId(1))

        assertThat(action.apply(plan(on, off), TxnId(2))).isEqualTo(ApplyResult.Applied(off))
        assertThat(airplane.on).isFalse()
    }

    @Test
    fun `airplane mode that the user had on stays on after the switch goes off`() = runTest {
        val airplane = FakeAirplane(on = true)
        val action = RadioKillSwitchAction(airplane, memory())

        assertThat(action.observe(target).value).isEqualTo(off)
        assertThat(action.apply(plan(off, on), TxnId(1))).isEqualTo(ApplyResult.Applied(on))
        assertThat(action.apply(plan(on, off), TxnId(2))).isEqualTo(ApplyResult.Applied(off))
        assertThat(airplane.sets).isEmpty()
        assertThat(airplane.on).isTrue()
    }

    @Test
    fun `off without a held mode plans no change`() = runTest {
        val action = RadioKillSwitchAction(FakeAirplane(on = true), memory())

        val outcome = action.plan(DesiredState(target, off, "test"), action.observe(target).copy(value = on))

        assertThat(outcome).isEqualTo(PlanOutcome.NoChange)
    }

    @Test
    fun `turning it on and turning it off both run at once`() = runTest {
        val airplane = FakeAirplane(on = false)
        val store = memory()
        val action = RadioKillSwitchAction(airplane, store)

        assertThat(action.apply(plan(off, on), TxnId(1))).isEqualTo(ApplyResult.Applied(on))
        assertThat(action.apply(plan(on, off), TxnId(2))).isEqualTo(ApplyResult.Applied(off))
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun `a refused command changes nothing and keeps the memory`() = runTest {
        val airplane = FakeAirplane(on = false).apply { result = ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "no root shell") }
        val store = memory()
        val action = RadioKillSwitchAction(airplane, store)

        val result = action.apply(plan(off, on), TxnId(1))

        assertThat(result).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat(store.state?.stock).isNull()
    }

    @Test
    fun `a command that does not take reads back off and clears the memory`() = runTest {
        val airplane = FakeAirplane(on = false).apply { ignore = true }
        val store = memory()
        val action = RadioKillSwitchAction(airplane, store)

        assertThat(action.apply(plan(off, on), TxnId(1))).isEqualTo(ApplyResult.Applied(off))
        assertThat(store.state?.stock).isNull()
    }

    @Test
    fun `a memory that cannot be written still changes and says the earlier mode was not saved`() = runTest {
        val airplane = FakeAirplane(on = false)
        val store = memory().apply { writable = false }
        val action = RadioKillSwitchAction(airplane, store)

        val result = action.apply(plan(off, on), TxnId(1))

        assertThat(result).isEqualTo(ApplyResult.Applied(on, oldValueNotSaved = true))
        assertThat(airplane.sets).containsExactly(true)
    }

    @Test
    fun `a memory that cannot be read counts as empty and the change applies`() = runTest {
        val airplane = FakeAirplane(on = false)
        val store = memory().apply { state = null }
        val action = RadioKillSwitchAction(airplane, store)

        assertThat(action.preflight(plan(off, on))).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(plan(off, on), TxnId(1))).isEqualTo(ApplyResult.Applied(on))
        assertThat(airplane.sets).containsExactly(true)
    }

    @Test
    fun `a revert with a memory that cannot be read has nothing to revert`() = runTest {
        val airplane = FakeAirplane(on = false)
        val store = memory()
        val action = RadioKillSwitchAction(airplane, store)
        action.apply(plan(off, on), TxnId(1))
        store.state = null

        assertThat(action.revert(record(1, off, on))).isInstanceOf(RevertResult.NothingToRevert::class.java)
    }

    @Test
    fun `the revert of on turns airplane mode off`() = runTest {
        val airplane = FakeAirplane(on = false)
        val action = RadioKillSwitchAction(airplane, memory())
        action.apply(plan(off, on), TxnId(1))

        val result = action.revert(record(1, off, on))

        assertThat(result).isEqualTo(RevertResult.Reverted(off))
        assertThat(airplane.on).isFalse()
    }

    @Test
    fun `the revert of on when the user already turned airplane mode off only clears the memory`() = runTest {
        val airplane = FakeAirplane(on = false)
        val store = memory()
        val action = RadioKillSwitchAction(airplane, store)
        action.apply(plan(off, on), TxnId(1))
        airplane.on = false

        val result = action.revert(record(1, off, on))

        assertThat(result).isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(store.state?.stock).isNull()
        airplane.on = true
        assertThat(action.observe(target).value).isEqualTo(off)
    }

    @Test
    fun `a revert without a stored snapshot has nothing to revert and sends no command`() = runTest {
        val airplane = FakeAirplane(on = true)
        val action = RadioKillSwitchAction(airplane, memory())

        val result = action.revert(record(9, off, on))

        assertThat(result).isInstanceOf(RevertResult.NothingToRevert::class.java)
        assertThat(airplane.sets).isEmpty()
    }

    @Test
    fun `a revert with an airplane mode that cannot be read still sets the earlier mode`() = runTest {
        val airplane = FakeAirplane(on = false)
        val action = RadioKillSwitchAction(airplane, memory())
        action.apply(plan(off, on), TxnId(1))
        airplane.sets.clear()
        airplane.unreadableUntilSet = true

        val result = action.revert(record(1, off, on))

        assertThat(airplane.sets).containsExactly(false)
        assertThat(result).isEqualTo(RevertResult.Reverted(off))
    }

    @Test
    fun `without the port the action is not supported`() = runTest {
        val action = RadioKillSwitchAction(null, memory())

        assertThat(action.observe(target).known).isFalse()
        assertThat(action.apply(plan(off, on), TxnId(1))).isEqualTo(ApplyResult.Unsupported)
        assertThat(action.revert(record(1, off, on))).isEqualTo(RevertResult.Unsupported)
    }
}
