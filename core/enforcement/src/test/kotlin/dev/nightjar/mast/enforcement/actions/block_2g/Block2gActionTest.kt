package dev.nightjar.mast.enforcement.actions.block_2g

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.network_type.NetworkTypeBlockAction
import dev.nightjar.mast.enforcement.actions.network_type.NetworkTypeBlocks
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskWriting
import dev.nightjar.mast.enforcement.mechanisms.nettype.Masks
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetRig
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeController
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeMechanism
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderReasons
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Test

class Block2gActionTest {
    /** The "enable 2G" reason of the phone service. */
    private class FakeReason(var mask: Long? = NetworkTypeBits.ALL_KNOWN) : Enable2gReasonPort {
        var missing = false
        var ignoreWrite = false
        val writes = mutableListOf<Long>()

        override suspend fun read(slot: Int): MaskReading = when {
            missing -> MaskReading.Unavailable(RootBinderReasons.API_MISSING)
            else -> mask?.let { MaskReading.Mask(it) } ?: MaskReading.Unavailable("busy")
        }

        override suspend fun write(slot: Int, mask: Long): MaskWriting {
            writes += mask
            if (!ignoreWrite) this.mask = mask
            return MaskWriting.Done
        }
    }

    private val net = NetRig()
    private val reason = FakeReason()
    private val fallback = NetworkTypeBlockAction(
        mechanism = NetworkTypeMechanism(net.controller, NetworkTypeBlocks.BLOCK_2G),
        capability = NetworkTypeBlocks.DISABLE_2G,
    )
    private val action = Block2gAction(reason, fallback)
    private val on = NetworkTypeBits.toHex(NetworkTypeBits.TWO_G)
    private val sim0 = Target(NetworkTypeBlocks.BLOCK_2G_ID, SimSlot(0))

    private fun desired(value: String) = DesiredState(sim0, value, "test")

    @Test
    fun `the reason path clears only the 2G bits and the controller stays untouched`() = runTest {
        val outcome = net.rig.runtime.execute(EnforcementRequest(action, desired(on), "user"))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(reason.mask).isEqualTo(NetworkTypeBits.ALL_KNOWN and NetworkTypeBits.TWO_G.inv())
        assertThat(net.mask()).isEqualTo(Masks.BASELINE)
        val record = net.rig.journal.persisted.first { it.featureId == NetworkTypeBlocks.BLOCK_2G_ID }
        assertThat(record.mechanism).isEqualTo(Block2gAction.MECHANISM)

        assertThat(action.revert(record)).isInstanceOf(RevertResult.Reverted::class.java)
        assertThat(reason.mask).isEqualTo(NetworkTypeBits.ALL_KNOWN)
    }

    @Test
    fun `a phone without the reason uses the controller`() = runTest {
        reason.missing = true

        val plan = (action.plan(desired(on), action.observe(sim0)) as PlanOutcome.Change).plan
        assertThat(plan.mechanism).isEqualTo(NetworkTypeController.MECHANISM)
        val outcome = net.rig.runtime.execute(EnforcementRequest(action, desired(on), "user"))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(net.mask()).isEqualTo(Masks.NO_2G)
        assertThat(reason.writes).isEmpty()
    }

    @Test
    fun `a write that does not hold is uncertain`() = runTest {
        reason.ignoreWrite = true
        val plan = (action.plan(desired(on), action.observe(sim0)) as PlanOutcome.Change).plan

        assertThat(action.apply(plan, TxnId(1))).isInstanceOf(ApplyResult.Uncertain::class.java)
    }

    @Test
    fun `the mask keeps other bits and never allows no type`() {
        val lteNr = NetworkTypeBits.ALL_KNOWN and NetworkTypeBits.TWO_G.inv() and NetworkTypeBits.THREE_G.inv()
        assertThat(Block2gAction.maskFor(lteNr, NetworkTypeBits.TWO_G)).isEqualTo(lteNr)
        assertThat(Block2gAction.maskFor(lteNr, 0L)).isEqualTo(lteNr or NetworkTypeBits.TWO_G)
        assertThat(Block2gAction.maskFor(0L, NetworkTypeBits.TWO_G))
            .isEqualTo(NetworkTypeBits.ALL_KNOWN and NetworkTypeBits.TWO_G.inv())
    }
}
