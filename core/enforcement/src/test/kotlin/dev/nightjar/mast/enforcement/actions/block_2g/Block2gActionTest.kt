package dev.nightjar.mast.enforcement.actions.block_2g

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.RefuseReason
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
import dev.nightjar.mast.enforcement.runtime.RefusalCause
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Test

class Block2gActionTest {
    /** The "enable 2G" reason of the phone service. */
    private class FakeReason(var mask: Long? = NetworkTypeBits.ALL_KNOWN) : Enable2gReasonPort {
        var missing = false
        var ignoreWrite = false

        /** The phone process is down: every read and write finds no phone service. */
        var phoneDown = false

        /** The mask that the phone keeps for a write; null keeps the written mask. */
        var keeps: ((Long) -> Long)? = null

        /** The answer of the write. */
        var answer: MaskWriting = MaskWriting.Done
        val writes = mutableListOf<Long>()

        override suspend fun read(slot: Int): MaskReading = when {
            phoneDown -> MaskReading.Unavailable(RootBinderReasons.SERVICE_NOT_READY)
            missing -> MaskReading.Unavailable(RootBinderReasons.API_MISSING)
            else -> mask?.let { MaskReading.Mask(it) } ?: MaskReading.Unavailable("busy")
        }

        override suspend fun write(slot: Int, mask: Long): MaskWriting {
            writes += mask
            if (!ignoreWrite) this.mask = keeps?.invoke(mask) ?: mask
            return answer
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
    fun `a write that ends on another mask is uncertain`() = runTest {
        // The phone keeps 2G off but also drops 3G: neither the old nor the wanted mask.
        reason.keeps = { it and NetworkTypeBits.THREE_G.inv() }
        val plan = (action.plan(desired(on), action.observe(sim0)) as PlanOutcome.Change).plan

        assertThat(action.apply(plan, TxnId(1))).isInstanceOf(ApplyResult.Uncertain::class.java)
    }

    @Test
    fun `a write that the phone does not take is refused as not ready`() = runTest {
        // Android drops the write while it has not loaded the SIM, and reads give its default mask.
        reason.ignoreWrite = true
        val plan = (action.plan(desired(on), action.observe(sim0)) as PlanOutcome.Change).plan

        assertThat(action.apply(plan, TxnId(1)))
            .isEqualTo(ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, Block2gAction.PHONE_NOT_READY))
    }

    @Test
    fun `a refused write leaves the mask and aborts with a cause that the phone ready event clears`() = runTest {
        reason.ignoreWrite = true
        reason.answer = MaskWriting.NotWritten(Enable2gReasonPort.NOT_TAKEN)

        val outcome = net.rig.runtime.execute(EnforcementRequest(action, desired(on), "user"))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat((outcome as TransactionOutcome.Aborted).cause).isEqualTo(RefusalCause.NOT_READY)
        assertThat(reason.mask).isEqualTo(NetworkTypeBits.ALL_KNOWN)
        assertThat(net.rig.journal.persisted.none { it.state == JournalState.COMMITTED }).isTrue()
    }

    @Test
    fun `a not taken answer whose read gives the new mask is applied`() = runTest {
        // The phone service answers false but keeps the new mask (the modem refused the radio update).
        reason.answer = MaskWriting.NotWritten(Enable2gReasonPort.NOT_TAKEN)

        val outcome = net.rig.runtime.execute(EnforcementRequest(action, desired(on), "user"))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(reason.mask).isEqualTo(NetworkTypeBits.ALL_KNOWN and NetworkTypeBits.TWO_G.inv())
    }

    @Test
    fun `a revert that the phone does not take is refused and the block stays`() = runTest {
        net.rig.runtime.execute(EnforcementRequest(action, desired(on), "user"))
        val record = net.rig.journal.persisted.first { it.featureId == NetworkTypeBlocks.BLOCK_2G_ID }
        reason.ignoreWrite = true

        assertThat(action.revert(record))
            .isEqualTo(RevertResult.Refused(RefuseReason.NOT_AVAILABLE, Block2gAction.PHONE_NOT_READY))
        assertThat(reason.mask).isEqualTo(NetworkTypeBits.ALL_KNOWN and NetworkTypeBits.TWO_G.inv())
    }

    @Test
    fun `any other refusal of the phone service is a failed write`() = runTest {
        reason.ignoreWrite = true
        reason.answer = MaskWriting.NotWritten("Not a valid network type mask.")
        val plan = (action.plan(desired(on), action.observe(sim0)) as PlanOutcome.Change).plan

        assertThat(action.apply(plan, TxnId(1))).isEqualTo(ApplyResult.Failed("Not a valid network type mask."))
    }

    @Test
    fun `a dead phone process is not ready, never a failed change, and uses no other path`() = runTest {
        reason.phoneDown = true

        // The old code read the error as a failed read and showed a failed change.
        assertThat(action.observe(sim0).value).isNull()
        val outcome = net.rig.runtime.execute(EnforcementRequest(action, desired(on), "user"))

        assertThat(outcome).isNotInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(outcome).isNotInstanceOf(TransactionOutcome.Failed::class.java)
        assertThat(net.rig.journal.persisted.none { it.state == JournalState.COMMITTED }).isTrue()
        assertThat(reason.writes).isEmpty()
        assertThat(net.mask()).isEqualTo(Masks.BASELINE)

        // The phone is back: the next run applies the block on the reason path.
        reason.phoneDown = false
        val next = net.rig.runtime.execute(EnforcementRequest(action, desired(on), "user"))
        assertThat(next).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(reason.mask).isEqualTo(NetworkTypeBits.ALL_KNOWN and NetworkTypeBits.TWO_G.inv())
    }

    @Test
    fun `an apply or revert while the phone process is down is refused as not ready`() = runTest {
        net.rig.runtime.execute(EnforcementRequest(action, desired(on), "user"))
        val record = net.rig.journal.persisted.first { it.featureId == NetworkTypeBlocks.BLOCK_2G_ID }
        val plan = (action.plan(desired(NetworkTypeBits.toHex(0L)), action.observe(sim0)) as PlanOutcome.Change).plan
        reason.phoneDown = true

        assertThat(action.preflight(plan))
            .isEqualTo(PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, Block2gAction.PHONE_SERVICE_DOWN))
        assertThat(action.apply(plan, TxnId(5)))
            .isEqualTo(ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, Block2gAction.PHONE_SERVICE_DOWN))
        assertThat(action.revert(record))
            .isEqualTo(RevertResult.Refused(RefuseReason.NOT_AVAILABLE, Block2gAction.PHONE_SERVICE_DOWN))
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
