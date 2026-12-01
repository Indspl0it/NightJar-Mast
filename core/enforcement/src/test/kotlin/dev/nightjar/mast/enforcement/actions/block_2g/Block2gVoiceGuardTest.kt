package dev.nightjar.mast.enforcement.actions.block_2g

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.network_type.NetworkTypeBlockAction
import dev.nightjar.mast.enforcement.actions.network_type.NetworkTypeBlocks
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskWriting
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetRig
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeMechanism
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The block 2G action with the voice guard: 2G goes off only after IMS voice registered. */
class Block2gVoiceGuardTest {
    private class FakeReason(var mask: Long = NetworkTypeBits.ALL_KNOWN) : Enable2gReasonPort {
        override suspend fun read(slot: Int): MaskReading = MaskReading.Mask(mask)

        override suspend fun write(slot: Int, mask: Long): MaskWriting {
            this.mask = mask
            return MaskWriting.Done
        }
    }

    private val net = NetRig()
    private val reason = FakeReason()
    private val toggles = FakeVolteSwitch(mapOf(0 to false, 1 to false))
    private var ready = 0
    private val guard = VoiceGuard(toggles, { ready++ })
    private val fallback = NetworkTypeBlockAction(
        mechanism = NetworkTypeMechanism(net.controller, NetworkTypeBlocks.BLOCK_2G),
        capability = NetworkTypeBlocks.DISABLE_2G,
    )
    private val action = Block2gAction(reason, fallback, guard)
    private val on = NetworkTypeBits.toHex(NetworkTypeBits.TWO_G)
    private val off = NetworkTypeBits.toHex(0L)
    private val sim0 = Target(NetworkTypeBlocks.BLOCK_2G_ID, SimSlot(0))
    private val noTwoG = NetworkTypeBits.ALL_KNOWN and NetworkTypeBits.TWO_G.inv()

    private fun desired(value: String) = DesiredState(sim0, value, "test")

    private suspend fun run(value: String): TransactionOutcome =
        net.rig.runtime.execute(EnforcementRequest(action, desired(value), "user"))

    @Test
    fun `registered voice blocks 2G at once and leaves VoLTE alone`() = runTest {
        guard.onImsEvent(0, true)

        assertThat(run(on)).isInstanceOf(TransactionOutcome.Committed::class.java)

        assertThat(reason.mask).isEqualTo(noTwoG)
        assertThat(toggles.writes).isEmpty()
    }

    @Test
    fun `voice not registered turns VoLTE on and keeps 2G on until the registration event`() = runTest {
        guard.onImsEvent(0, false)

        val first = run(on)

        assertThat(first).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat(reason.mask).isEqualTo(NetworkTypeBits.ALL_KNOWN)
        assertThat(toggles.volte[0]).isTrue()
        assertThat(net.rig.journal.persisted.filter { it.featureId == NetworkTypeBlocks.BLOCK_2G_ID }).isEmpty()

        guard.onImsEvent(0, true)
        assertThat(ready).isEqualTo(1)
        assertThat(run(on)).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(reason.mask).isEqualTo(noTwoG)
        assertThat(toggles.volte[0]).isTrue()
    }

    @Test
    fun `the revert of the 2G block puts VoLTE back to its old value`() = runTest {
        guard.onImsEvent(0, false)
        run(on)
        guard.onImsEvent(0, true)
        run(on)
        val record = net.rig.journal.persisted.first { it.featureId == NetworkTypeBlocks.BLOCK_2G_ID }

        assertThat(action.revert(record)).isInstanceOf(RevertResult.Reverted::class.java)

        assertThat(reason.mask).isEqualTo(NetworkTypeBits.ALL_KNOWN)
        assertThat(toggles.volte[0]).isFalse()
    }

    @Test
    fun `2G wanted again while VoLTE is pending puts VoLTE back`() = runTest {
        guard.onImsEvent(0, false)
        run(on)
        assertThat(toggles.volte[0]).isTrue()

        run(off)

        assertThat(toggles.volte[0]).isFalse()
        assertThat(guard.isPending(0)).isFalse()
    }

    @Test
    fun `a report of no registration keeps 2G on and the next change is refused with a reason`() = runTest {
        guard.onImsEvent(0, false)
        run(on)

        guard.onImsEvent(0, false)

        assertThat(reason.mask).isEqualTo(NetworkTypeBits.ALL_KNOWN)
        assertThat(toggles.volte[0]).isFalse()
        assertThat(guard.reasons.value).containsExactly(0, VoiceGuardReason.IMS_NOT_REGISTERED)
    }

    @Test
    fun `a phone that gives no registration report and has VoLTE off turns VoLTE on and keeps 2G on`() = runTest {
        assertThat(run(on)).isNotInstanceOf(TransactionOutcome.Committed::class.java)

        assertThat(reason.mask).isEqualTo(NetworkTypeBits.ALL_KNOWN)
        assertThat(toggles.writes).containsExactly(0 to true)
    }

    @Test
    fun `a phone that gives no registration report and has VoLTE on lets 2G be blocked`() = runTest {
        toggles.volte[0] = true

        assertThat(run(on)).isInstanceOf(TransactionOutcome.Committed::class.java)

        assertThat(reason.mask).isEqualTo(noTwoG)
        assertThat(toggles.writes).isEmpty()
        assertThat(guard.reasons.value).isEmpty()
    }

    @Test
    fun `one SIM with VoLTE pending does not hold the other SIM`() = runTest {
        guard.onImsEvent(0, false)
        guard.onImsEvent(1, true)
        run(on)

        val sim1 = Target(NetworkTypeBlocks.BLOCK_2G_ID, SimSlot(1))
        val outcome = net.rig.runtime.execute(EnforcementRequest(action, DesiredState(sim1, on, "test"), "user"))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(toggles.volte[1]).isFalse()
        assertThat(guard.isPending(0)).isTrue()
    }
}
