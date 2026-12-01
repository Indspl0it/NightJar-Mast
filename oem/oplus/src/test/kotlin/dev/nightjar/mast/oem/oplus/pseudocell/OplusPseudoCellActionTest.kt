package dev.nightjar.mast.oem.oplus.pseudocell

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
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.test.runTest
import org.junit.Test

class OplusPseudoCellActionTest {
    private val action = OplusPseudoCellAction()
    private val target = Target(OplusPseudoCellAction.FEATURE_ID, SimSlot.DEVICE)
    private val plan = Plan(target, "00", false, "01", "oem_ril")

    @Test
    fun `the action needs the pseudo cell capability and is emergency sensitive`() {
        assertThat(action.featureId).isEqualTo("oplus_pseudo_cell")
        assertThat(action.meta.requires).containsExactly(CapabilityId("oem.pseudocell.mode"))
        assertThat(action.signallingCost).isFalse()
    }

    @Test
    fun `nothing is read, planned or applied on a phone without a send path`() = runTest {
        val actual = action.observe(target)

        assertThat(actual.known).isFalse()
        assertThat(action.plan(DesiredState(target, "01", "lockdown"), actual)).isEqualTo(PlanOutcome.Unknown)
        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Unsupported)
        assertThat(action.apply(plan, TxnId(1))).isEqualTo(ApplyResult.Unsupported)
    }

    @Test
    fun `a revert has nothing to restore`() = runTest {
        val record = JournalRecord(
            txnId = TxnId(1),
            featureId = OplusPseudoCellAction.FEATURE_ID,
            actionId = OplusPseudoCellAction.FEATURE_ID,
            mechanism = "oem_ril",
            target = "oplus_pseudo_cell",
            sim = SimSlot.DEVICE,
            prevValue = "00",
            newValue = "01",
            state = JournalState.COMMITTED,
            committedMs = 2_000L,
            trigger = "lockdown",
            begunMs = 1_000,
        )

        assertThat(action.revert(record)).isInstanceOf(RevertResult.NothingToRevert::class.java)
    }
}
