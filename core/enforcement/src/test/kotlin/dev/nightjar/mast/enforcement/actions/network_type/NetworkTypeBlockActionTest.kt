package dev.nightjar.mast.enforcement.actions.network_type

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.mechanisms.nettype.Masks
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetRig
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeMechanism
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkTypeBlockActionTest {
    private val net = NetRig()
    private val block2g = NetworkTypeBlockAction(
        mechanism = NetworkTypeMechanism(net.controller, NetworkTypeBlocks.BLOCK_2G),
        capability = NetworkTypeBlocks.DISABLE_2G,
    )
    private val block3g = NetworkTypeBlockAction(
        mechanism = NetworkTypeMechanism(net.controller, NetworkTypeBlocks.BLOCK_3G),
        capability = NetworkTypeBlocks.DISABLE_3G,
    )
    private val sim0 = Target(NetworkTypeBlocks.BLOCK_2G_ID, SimSlot(0))

    private fun desired(action: NetworkTypeBlockAction, value: String) =
        DesiredState(Target(action.featureId, SimSlot(0)), value, "test")

    @Test
    fun `on blocks every type of the group and off blocks none`() {
        assertThat(NetworkTypeBlockAction.encode(NetworkTypeBlocks.BLOCK_2G, "on"))
            .isEqualTo(NetworkTypeBits.toHex(NetworkTypeBits.TWO_G))
        assertThat(NetworkTypeBlockAction.encode(NetworkTypeBlocks.BLOCK_3G, "on"))
            .isEqualTo(NetworkTypeBits.toHex(NetworkTypeBits.THREE_G))
        assertThat(NetworkTypeBlockAction.encode(NetworkTypeBlocks.BLOCK_2G, "off")).isEqualTo(Masks.OFF)
        assertThat(NetworkTypeBlockAction.encode(NetworkTypeBlocks.BLOCK_2G, "suggest")).isNull()
        assertThat(block2g.encode("on")).isEqualTo(block2g.onValue)
        assertThat(block2g.offValue).isEqualTo(Masks.OFF)
    }

    @Test
    fun `the registration names the feature and the control capability it needs`() {
        assertThat(block2g.meta.id).isEqualTo("block_2g")
        assertThat(block2g.featureId).isEqualTo("block_2g")
        assertThat(block2g.meta.requires).containsExactly(NetworkTypeBlocks.DISABLE_2G)
        assertThat(block3g.meta.requires).containsExactly(NetworkTypeBlocks.DISABLE_3G)
        assertThat(block2g.signallingCost).isTrue()
    }

    @Test
    fun `block 2G through the runtime records the mask and its revert restores it`() = runTest {
        val outcome = net.rig.runtime.execute(EnforcementRequest(block2g, desired(block2g, block2g.onValue), "user"))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(net.mask()).isEqualTo(Masks.NO_2G)
        val record = net.rig.journal.persisted.first { it.featureId == "block_2g" }
        assertThat(record.prevValue).isEqualTo(Masks.OFF)

        val reverted = block2g.revert(record)

        assertThat(reverted).isInstanceOf(RevertResult.Reverted::class.java)
        assertThat(net.mask()).isEqualTo(Masks.BASELINE)
    }

    @Test
    fun `block 2G and block 3G combine in one mask`() = runTest {
        apply(block2g, block2g.onValue)
        apply(block3g, block3g.onValue)

        assertThat(net.mask()).isEqualTo(Masks.NO_2G_NO_3G)
    }

    @Test
    fun `a block applies at once`() = runTest {
        val plan = (block2g.plan(desired(block2g, block2g.onValue), block2g.observe(sim0)) as PlanOutcome.Change).plan

        val result = block2g.apply(plan, TxnId(1L))

        assertThat(result).isInstanceOf(ApplyResult.Applied::class.java)
        assertThat(net.mask()).isEqualTo(Masks.NO_2G)
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun `turning the block off applies at once`() = runTest {
        apply(block2g, block2g.onValue)

        val offPlan = (block2g.plan(desired(block2g, block2g.offValue), block2g.observe(sim0)) as PlanOutcome.Change).plan
        val off = block2g.apply(offPlan, TxnId(2L))

        assertThat(off).isInstanceOf(ApplyResult.Applied::class.java)
        assertThat(net.mask()).isEqualTo(Masks.BASELINE)
    }

    @Test
    fun `a put-back that blocks a type again puts the block back`() = runTest {
        net.rig.runtime.execute(EnforcementRequest(block2g, desired(block2g, block2g.onValue), "user"))
        val blocking = net.rig.journal.persisted.first { it.featureId == "block_2g" }
        assertThat(block2g.revert(blocking)).isInstanceOf(RevertResult.Reverted::class.java)
        assertThat(net.mask()).isEqualTo(Masks.BASELINE)
        // The record of a removal: its old value blocks 2G, the value it set blocks nothing.
        val removal = blocking.copy(prevValue = blocking.newValue, newValue = blocking.prevValue)
        assertThat(block2g.revert(removal)).isInstanceOf(RevertResult.Reverted::class.java)
        assertThat(net.mask()).isEqualTo(Masks.NO_2G)
    }

    @Test
    fun `a value with bits outside the group is not planned`() = runTest {
        val wrong = NetworkTypeBits.toHex(NetworkTypeBits.THREE_G)

        assertThat(block2g.plan(desired(block2g, wrong), block2g.observe(sim0))).isEqualTo(PlanOutcome.Unknown)
        assertThat(block2g.plan(desired(block2g, "zz"), block2g.observe(sim0))).isEqualTo(PlanOutcome.Unknown)
    }

    /** Applies [value] directly. */
    private suspend fun apply(action: NetworkTypeBlockAction, value: String) {
        val target = Target(action.featureId, SimSlot(0))
        val plan = (action.plan(desired(action, value), action.observe(target)) as PlanOutcome.Change).plan
        assertThat(action.preflight(plan)).isEqualTo(PreflightResult.Ready)
        assertThat(action.apply(plan, TxnId(1L))).isInstanceOf(ApplyResult.Applied::class.java)
    }
}
