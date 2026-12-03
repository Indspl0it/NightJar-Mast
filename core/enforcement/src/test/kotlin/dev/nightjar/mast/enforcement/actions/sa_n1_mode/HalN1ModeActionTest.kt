package dev.nightjar.mast.enforcement.actions.sa_n1_mode

import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.sa_n1_mode.HalN1ModeAction.Companion.OFF
import dev.nightjar.mast.enforcement.actions.sa_n1_mode.HalN1ModeAction.Companion.ON
import dev.nightjar.mast.enforcement.actions.support.InMemoryActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.PreferredAction
import kotlinx.coroutines.test.runTest
import org.junit.Test

class HalN1ModeActionTest {
    private class FakeHal(var n1: Boolean? = false) : N1ModePort {
        var ignoreSet = false
        val sets = mutableListOf<Boolean>()

        override suspend fun read(sim: SimSlot): Boolean? = n1

        override suspend fun set(sim: SimSlot, enabled: Boolean, txn: TxnId): ControlResult {
            sets += enabled
            if (!ignoreSet) n1 = enabled
            return ControlResult.Done(null)
        }
    }

    private val sim = SimSlot(0)
    private val target = Target(HalN1ModeAction.FEATURE_ID, sim)
    private val hal = FakeHal()
    private val memory = InMemoryActionMemoryStore(N1ModeMemory())
    private val action = HalN1ModeAction(hal, memory)

    private fun plan(from: String, to: String) = Plan(target, from, false, to, HalN1ModeAction.MECHANISM, risky = true)

    private fun record(prev: String, new: String) = JournalRecord(
        txnId = TxnId(1),
        featureId = HalN1ModeAction.FEATURE_ID,
        actionId = HalN1ModeAction.FEATURE_ID,
        mechanism = HalN1ModeAction.MECHANISM,
        target = HalN1ModeAction.FEATURE_ID,
        sim = sim,
        prevValue = prev,
        newValue = new,
        state = JournalState.COMMITTED,
        committedMs = 2_000L,
        trigger = "user",
        begunMs = 1_000,
    )

    @Test
    fun `on stores the earlier mode, turns N1 on and off puts the earlier mode back`() = runTest {
        assertThat(action.observe(target).value).isEqualTo(OFF)

        assertThat(action.apply(plan(OFF, ON), TxnId(1))).isEqualTo(ApplyResult.Applied(ON))
        assertThat(hal.n1).isTrue()
        assertThat(memory.state?.before).containsExactly("0", false)
        assertThat(action.observe(target).value).isEqualTo(ON)

        assertThat(action.revert(record(OFF, ON))).isEqualTo(RevertResult.Reverted(OFF))
        assertThat(hal.n1).isFalse()
        assertThat(memory.state?.before).isEmpty()
    }

    @Test
    fun `off while a mode is still stored plans a clean-up that the runtime accepts and clears the memory`() = runTest {
        action.apply(plan(OFF, ON), TxnId(1))
        // A modem restart turned N1 off: the value reads off, but the earlier mode is still stored.
        hal.n1 = false
        val actual = action.observe(target)
        assertThat(actual.value).isEqualTo(OFF)

        val outcome = action.plan(DesiredState(target, OFF, "test"), actual)

        val clean = (outcome as PlanOutcome.Change).plan
        assertThat(clean.previousAbsent).isTrue()
        assertThat(EnforcementRuntime.expectsBefore(clean, actual)).isTrue()
        action.apply(clean, TxnId(2))
        assertThat(memory.state?.before).isEmpty()
        assertThat(action.plan(DesiredState(target, OFF, "test"), action.observe(target))).isEqualTo(PlanOutcome.NoChange)
    }

    @Test
    fun `N1 that the user had on stays on after off`() = runTest {
        hal.n1 = true
        action.apply(plan(OFF, ON), TxnId(1))
        action.apply(plan(ON, OFF), TxnId(2))

        assertThat(hal.n1).isTrue()
        assertThat(hal.sets).isEmpty()
    }

    @Test
    fun `a memory that cannot be read counts as empty and N1 turns on`() = runTest {
        memory.state = null

        assertThat(action.preflight(plan(OFF, ON))).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(plan(OFF, ON), TxnId(1))).isEqualTo(ApplyResult.Applied(ON))
        assertThat(hal.n1).isTrue()
    }

    @Test
    fun `a memory that cannot be written still turns N1 on and says the earlier mode was not saved`() = runTest {
        memory.writable = false

        assertThat(action.apply(plan(OFF, ON), TxnId(1))).isEqualTo(ApplyResult.Applied(ON, oldValueNotSaved = true))
        assertThat(hal.n1).isTrue()
    }

    @Test
    fun `an N1 mode that cannot be read still turns on and says the earlier mode was not saved`() = runTest {
        hal.n1 = null

        assertThat(action.preflight(plan(OFF, ON))).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(plan(OFF, ON), TxnId(1))).isEqualTo(ApplyResult.Applied(ON, oldValueNotSaved = true))
        assertThat(hal.sets).containsExactly(true)
        assertThat(memory.state?.before).isEmpty()
    }

    @Test
    fun `a revert with a memory that cannot be read has nothing to revert`() = runTest {
        action.apply(plan(OFF, ON), TxnId(1))
        memory.state = null

        assertThat(action.revert(record(OFF, ON))).isInstanceOf(RevertResult.NothingToRevert::class.java)
    }

    @Test
    fun `a set that does not hold is uncertain`() = runTest {
        hal.ignoreSet = true

        assertThat(action.apply(plan(OFF, ON), TxnId(1))).isInstanceOf(ApplyResult.Uncertain::class.java)
    }

    @Test
    fun `no HAL is unknown and plans nothing`() = runTest {
        val none = HalN1ModeAction(null, memory)

        assertThat(none.observe(target).known).isFalse()
        assertThat(none.plan(DesiredState(target, ON, "test"), none.observe(target))).isEqualTo(PlanOutcome.Unknown)
    }

    @Test
    fun `the preferred action wins while it works and a revert follows its record`() = runTest {
        val oem = HalN1ModeAction(FakeHal(), InMemoryActionMemoryStore(N1ModeMemory()))
        var oemWorks = true
        val chosen = PreferredAction(oem, "oem_mechanism", { oemWorks }, action)

        assertThat(chosen.featureId).isEqualTo(HalN1ModeAction.FEATURE_ID)
        oemWorks = false
        val change = chosen.plan(DesiredState(target, ON, "test"), chosen.observe(target)) as PlanOutcome.Change
        assertThat(change.plan.mechanism).isEqualTo(HalN1ModeAction.MECHANISM)
        assertThat(chosen.apply(change.plan, TxnId(1))).isEqualTo(ApplyResult.Applied(ON))
        assertThat(hal.n1).isTrue()

        oemWorks = true
        assertThat(chosen.revert(record(OFF, ON))).isEqualTo(RevertResult.Reverted(OFF))
        assertThat(hal.n1).isFalse()
    }
}
