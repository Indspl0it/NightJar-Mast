package dev.nightjar.mast.enforcement.actions.forwarding_revert

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ForwardingRevertActionTest {
    private val target = Target(ForwardingRevertAction.ID, SimSlot(1))
    private val on = ForwardingRevertAction.FORWARDING
    private val off = ForwardingRevertAction.NOT_FORWARDING

    private class FakeForwarding : ForwardingPort {
        val forwarding = mutableMapOf(0 to false, 1 to true)
        val erases = mutableListOf<Int>()
        var result: ControlResult = ControlResult.Done(null)

        /** Indicator values that the indicator shows after an erase, before it shows the real value. */
        var lagValues = 0

        /** True while the indicator never follows the erase. */
        var stuck = false

        override suspend fun isForwarding(slot: Int): Boolean? = forwarding[slot]

        override fun indicatorChanges(slot: Int): Flow<Boolean> = flow {
            repeat(lagValues) { emit(true) }
            if (stuck) {
                emit(true)
                awaitCancellation()
            }
            forwarding[slot]?.let { emit(it) }
        }

        override suspend fun erase(slot: Int): ControlResult {
            erases += slot
            if (result is ControlResult.Done && !stuck) forwarding[slot] = false
            return result
        }
    }

    private val port = FakeForwarding()
    private val action = ForwardingRevertAction(port, settleMs = 1_000L)

    private fun plan() = Plan(target, on, false, off, ForwardingRevertAction.MECHANISM)

    @Test
    fun `only on is encoded`() {
        assertThat(ForwardingRevertAction.encode("on")).isEqualTo(off)
        assertThat(ForwardingRevertAction.encode("suggest")).isNull()
        assertThat(ForwardingRevertAction.encode("off")).isNull()
    }

    @Test
    fun `active forwarding is erased on its own SIM`() = runTest {
        val change = (action.plan(DesiredState(target, off, "user"), action.observe(target)) as PlanOutcome.Change).plan

        assertThat(action.apply(change, TxnId(1))).isEqualTo(ApplyResult.Applied(off, oldValueNotSaved = true))
        assertThat(port.erases).containsExactly(1)
    }

    @Test
    fun `the action waits for the indicator change after the erase`() = runTest {
        port.lagValues = 3

        assertThat(action.apply(plan(), TxnId(1))).isEqualTo(ApplyResult.Applied(off, oldValueNotSaved = true))
    }

    @Test
    fun `an indicator that never clears reports forwarding after the longest wait`() = runTest {
        // The erase cleared nothing: the indicator still shows forwarding on the last read.
        port.stuck = true

        assertThat(action.apply(plan(), TxnId(1))).isEqualTo(ApplyResult.Applied(on, oldValueNotSaved = true))
    }

    @Test
    fun `no forwarding plans nothing`() = runTest {
        val sim0 = Target(ForwardingRevertAction.ID, SimSlot(0))

        assertThat(action.plan(DesiredState(sim0, off, "user"), action.observe(sim0))).isEqualTo(PlanOutcome.NoChange)
    }

    @Test
    fun `a refused erase is reported`() = runTest {
        port.result = ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "no_root")

        assertThat(action.apply(plan(), TxnId(1))).isInstanceOf(ApplyResult.Refused::class.java)
    }

    @Test
    fun `a revert never forwards calls again`() = runTest {
        val record = JournalRecord(
            txnId = TxnId(1),
            featureId = ForwardingRevertAction.ID,
            actionId = ForwardingRevertAction.ID,
            mechanism = ForwardingRevertAction.MECHANISM,
            target = "forwarding_revert/1",
            sim = SimSlot(1),
            prevValue = on,
            newValue = off,
            state = JournalState.COMMITTED,
            committedMs = 2_000L,
            trigger = "user",
            begunMs = 1_000,
        )

        assertThat(action.revert(record)).isInstanceOf(RevertResult.NothingToRevert::class.java)
    }
}
