package dev.nightjar.mast.enforcement.actions.apply_now_restart

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.support.InMemoryActionMemoryStore
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ApplyNowRestartActionTest {
    private val target = Target(ApplyNowRestartAction.ID, SimSlot.DEVICE)
    private val ran = ApplyNowRestartAction.RAN
    private val idle = ApplyNowRestartAction.IDLE

    private class FakeRestarts : RestartActions {
        var outcome = RestartOutcome.DONE
        var modemRestarts = 0

        override suspend fun restartModem(): RestartOutcome {
            modemRestarts++
            return outcome
        }

        override suspend fun restartPhoneProcess(): RestartOutcome = RestartOutcome.DONE
    }

    private val restarts = FakeRestarts()
    private val store = InMemoryActionMemoryStore(RestartMemory())
    private val action = ApplyNowRestartAction(restarts, store)

    private fun plan(from: String, to: String) = Plan(target, from, false, to, ApplyNowRestartAction.MECHANISM)

    private fun record(prev: String, new: String) = JournalRecord(
        txnId = TxnId(1),
        featureId = ApplyNowRestartAction.ID,
        actionId = ApplyNowRestartAction.ID,
        mechanism = ApplyNowRestartAction.MECHANISM,
        target = "apply_now_restart",
        sim = SimSlot.DEVICE,
        prevValue = prev,
        newValue = new,
        state = JournalState.COMMITTED,
        committedMs = 2_000L,
        trigger = "user",
        begunMs = 1_000,
    )

    @Test
    fun `only on and off are encoded`() {
        assertThat(ApplyNowRestartAction.encode("on")).isEqualTo(ran)
        assertThat(ApplyNowRestartAction.encode("off")).isEqualTo(idle)
        assertThat(ApplyNowRestartAction.encode("auto:likely_attack")).isNull()
    }

    @Test
    fun `on runs one restart and reads back ran`() = runTest {
        val change = (action.plan(DesiredState(target, ran, "user"), action.observe(target)) as PlanOutcome.Change).plan

        assertThat(action.preflight(change)).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(change, TxnId(1))).isEqualTo(ApplyResult.Applied(ran))
        assertThat(restarts.modemRestarts).isEqualTo(1)
        assertThat(action.observe(target).value).isEqualTo(ran)
    }

    @Test
    fun `on that stays on never restarts again`() = runTest {
        action.apply(plan(idle, ran), TxnId(1))
        val again = ApplyNowRestartAction(restarts, store)

        assertThat(again.plan(DesiredState(target, ran, "user"), again.observe(target))).isEqualTo(PlanOutcome.NoChange)
    }

    @Test
    fun `off clears the mark without a restart`() = runTest {
        action.apply(plan(idle, ran), TxnId(1))

        assertThat(action.apply(plan(ran, idle), TxnId(2))).isEqualTo(ApplyResult.Applied(idle))
        assertThat(restarts.modemRestarts).isEqualTo(1)
    }

    @Test
    fun `a restart that did nothing removes the mark`() = runTest {
        restarts.outcome = RestartOutcome.NO_ROOT

        val result = action.apply(plan(idle, ran), TxnId(1))

        assertThat(result).isInstanceOf(ApplyResult.Refused::class.java)
        assertThat(action.observe(target).value).isEqualTo(idle)
    }

    @Test
    fun `a restart without an answer in time keeps the mark`() = runTest {
        restarts.outcome = RestartOutcome.FAILED

        assertThat(action.apply(plan(idle, ran), TxnId(1))).isInstanceOf(ApplyResult.Uncertain::class.java)
        assertThat(action.observe(target).value).isEqualTo(ran)
    }

    @Test
    fun `a memory that cannot be read counts as empty and the restart runs`() = runTest {
        store.state = null

        assertThat(action.preflight(plan(idle, ran))).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(plan(idle, ran), TxnId(1))).isEqualTo(ApplyResult.Applied(ran))
        assertThat(restarts.modemRestarts).isEqualTo(1)
    }

    @Test
    fun `a memory that cannot be written still restarts and says the mark was not saved`() = runTest {
        store.writable = false

        assertThat(action.apply(plan(idle, ran), TxnId(1))).isEqualTo(ApplyResult.Applied(ran, oldValueNotSaved = true))
        assertThat(restarts.modemRestarts).isEqualTo(1)
    }

    @Test
    fun `a revert reports reverted when the mark cannot be written`() = runTest {
        action.apply(plan(idle, ran), TxnId(1))
        store.writable = false

        assertThat(action.revert(record(idle, ran))).isEqualTo(RevertResult.Reverted(idle))
    }

    @Test
    fun `without the restart actions every restart is refused`() = runTest {
        val none = ApplyNowRestartAction(null, store)

        assertThat(none.preflight(plan(idle, ran))).isInstanceOf(PreflightResult.Refused::class.java)
        assertThat(none.apply(plan(idle, ran), TxnId(1))).isInstanceOf(ApplyResult.Refused::class.java)
    }

    @Test
    fun `a changed value is refused`() = runTest {
        assertThat(action.apply(plan(ran, idle), TxnId(1))).isInstanceOf(ApplyResult.Refused::class.java)
    }

    @Test
    fun `a revert removes the mark and never restarts`() = runTest {
        action.apply(plan(idle, ran), TxnId(1))

        assertThat(action.revert(record(idle, ran))).isEqualTo(RevertResult.Reverted(idle))
        assertThat(action.observe(target)).isEqualTo(ActualState(target, idle))
        assertThat(restarts.modemRestarts).isEqualTo(1)
        assertThat(action.revert(record(ran, idle))).isInstanceOf(RevertResult.Refused::class.java)
        assertThat(restarts.modemRestarts).isEqualTo(1)
    }
}
