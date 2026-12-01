package dev.nightjar.mast.enforcement.mechanisms.qminas

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.Plan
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
import dev.nightjar.mast.enforcement.mechanisms.qminas.SysSelPref.ChangeDuration
import dev.nightjar.mast.enforcement.mechanisms.qminas.SysSelPref.ModeReading
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class QmiNasPreferenceTest {
    private val bridge = FakeBridgeNas(mode = ALL)
    private val adapter = adapter(ChangeDuration.POWER_CYCLE)
    private val target = Target("modem_mode_preference", SimSlot.DEVICE)

    private fun adapter(duration: ChangeDuration) =
        QmiNasPreference(bridge, duration, 1.seconds, 1.seconds)

    // ---------------------------------------------------------------------------------------------
    // Read and capture

    @Test
    fun `observe reads the mode preference as two little-endian bytes`() = runTest {
        assertThat(adapter.observe(target).value).isEqualTo(SysSelPref.valueOf(ALL))
        assertThat(SysSelPref.valueOf(LTE_NR)).isEqualTo("5000")
        assertThat(bridge.reads).containsExactly(SysSelPref.GET_MSG_ID)
    }

    @Test
    fun `observe is unknown for a SIM slot target, no answer, a QMI error or a broken response`() = runTest {
        assertThat(adapter.observe(Target("x", SimSlot(0))).known).isFalse()
        bridge.unavailable = true
        assertThat(adapter.observe(target).known).isFalse()
        bridge.unavailable = false
        bridge.qmiError = true
        assertThat(adapter.observe(target).known).isFalse()
        bridge.qmiError = false
        bridge.cutResponse = true
        assertThat(adapter.observe(target).known).isFalse()
    }

    @Test
    fun `a port that throws or hangs gives an unknown value`() = runTest {
        bridge.throwOnRead = true
        assertThat(adapter.observe(target).known).isFalse()
        bridge.throwOnRead = false
        bridge.hangOnRead = true
        assertThat(adapter.observe(target).known).isFalse()
    }

    // ---------------------------------------------------------------------------------------------
    // Preflight

    @Test
    fun `preflight is ready for a sendable change from the current value`() = runTest {
        assertThat(adapter.preflight(plan(ALL, LTE_NR))).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `preflight refuses a new mode the bridge would refuse`() = runTest {
        // No 3GPP bit: CDMA 1x only.
        assertRefused(adapter.preflight(plan(ALL, 0x0001)), RefuseReason.NOT_ALLOW_LISTED)
        // An unknown bit.
        assertRefused(adapter.preflight(plan(ALL, 0x0090)), RefuseReason.NOT_ALLOW_LISTED)
    }

    @Test
    fun `a previous mode that cannot be sent back does not stop the change`() = runTest {
        bridge.mode = 0x0002
        assertThat(adapter.preflight(plan(0x0002, LTE_NR))).isEqualTo(PreflightResult.Ready)
        val result = adapter.apply(plan(0x0002, LTE_NR), TXN)
        assertThat(result).isInstanceOf(ApplyResult.Applied::class.java)
    }

    @Test
    fun `preflight refuses after a change and is ready without an answer`() = runTest {
        bridge.mode = LTE
        assertRefused(adapter.preflight(plan(ALL, LTE_NR)), RefuseReason.PREV_MISMATCH)
        bridge.unavailable = true
        assertThat(adapter.preflight(plan(LTE, LTE_NR))).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `a change with an unknown previous mode is sent with no expected value and says the old value is not saved`() = runTest {
        val unknown = plan(ALL, LTE_NR).copy(previousValue = null, previousUnknown = true)

        val result = adapter.apply(unknown, TXN)

        assertThat(result).isEqualTo(ApplyResult.Applied("5000", oldValueNotSaved = true))
        assertThat(bridge.writes.single().expectPrev).isNull()
    }

    @Test
    fun `a revert with a mode that cannot be read sends the previous mode with no expected value`() = runTest {
        bridge.unavailable = true

        val result = adapter.revert(record(ALL, LTE_NR), REVERT_TXN)

        assertThat(result).isInstanceOf(RevertResult.Reverted::class.java)
        assertThat(bridge.writes.single().expectPrev).isNull()
    }

    @Test
    fun `without a port, for a SIM slot or another mechanism nothing is supported`() = runTest {
        val none = QmiNasPreference(null, ChangeDuration.POWER_CYCLE, 1.seconds, 1.seconds)
        assertThat(none.preflight(plan(ALL, LTE_NR))).isEqualTo(PreflightResult.Unsupported)
        assertThat(none.apply(plan(ALL, LTE_NR), TXN)).isEqualTo(ApplyResult.Unsupported)
        assertThat(adapter.preflight(plan(ALL, LTE_NR).copy(target = Target("x", SimSlot(1))))).isEqualTo(PreflightResult.Unsupported)
        assertThat(adapter.preflight(plan(ALL, LTE_NR).copy(mechanism = "other"))).isEqualTo(PreflightResult.Unsupported)
    }

    // ---------------------------------------------------------------------------------------------
    // Apply

    @Test
    fun `apply sends SetSysSelPref with the mode, the duration, the previous value`() = runTest {
        val result = adapter.apply(plan(ALL, LTE_NR), TXN)

        assertThat(result).isEqualTo(ApplyResult.Applied("5000"))
        val sent = bridge.writes.single()
        assertThat(sent.msgId).isEqualTo(SysSelPref.SET_MSG_ID)
        assertThat(sent.tlvs).isEqualTo(byteArrayOf(0x11, 2, 0, 0x50, 0, 0x17, 1, 0, 0))
        assertThat(sent.expectPrev).isEqualTo(SysSelPref.bytesOf(ALL))
        assertThat(sent.txn).isEqualTo(TXN)
        assertThat(adapter.verify(plan(ALL, LTE_NR))).isInstanceOf(VerifyResult.Verified::class.java)
    }

    @Test
    fun `a permanent adapter sends the permanent duration`() = runTest {
        adapter(ChangeDuration.PERMANENT).apply(plan(ALL, LTE_NR), TXN)
        assertThat(bridge.writes.single().tlvs.last()).isEqualTo(1.toByte())
    }

    @Test
    fun `apply reads the mode itself when the bridge gives no read-back`() = runTest {
        bridge.readBack = false
        assertThat(adapter.apply(plan(ALL, LTE_NR), TXN)).isEqualTo(ApplyResult.Applied("5000"))
    }

    @Test
    fun `a read-back that differs is uncertain`() = runTest {
        bridge.ignoreWrites = true
        assertThat(adapter.apply(plan(ALL, LTE_NR), TXN)).isInstanceOf(ApplyResult.Uncertain::class.java)
    }

    @Test
    fun `a bridge refusal passes through and a write without an answer is uncertain`() = runTest {
        bridge.mode = LTE
        assertThat(adapter.apply(plan(ALL, LTE_NR), TXN)).isEqualTo(ApplyResult.Refused(RefuseReason.PREV_MISMATCH, "prev"))
        bridge.mode = ALL
        bridge.hangOnWrite = true
        assertThat(adapter.apply(plan(ALL, LTE_NR), TXN)).isInstanceOf(ApplyResult.Uncertain::class.java)
    }

    // ---------------------------------------------------------------------------------------------
    // Revert

    @Test
    fun `revert sends the captured previous mode with the transaction value as expected value`() = runTest {
        adapter.apply(plan(ALL, LTE_NR), TXN)
        bridge.writes.clear()

        val result = adapter.revert(record(prev = ALL, new = LTE_NR), REVERT_TXN)

        assertThat(result).isEqualTo(RevertResult.Reverted(SysSelPref.valueOf(ALL)))
        val sent = bridge.writes.single()
        assertThat(sent.expectPrev).isEqualTo(SysSelPref.bytesOf(LTE_NR))
        assertThat(sent.txn).isEqualTo(REVERT_TXN)
        assertThat(bridge.mode).isEqualTo(ALL)
    }

    @Test
    fun `revert does nothing at the previous value and refuses a third value`() = runTest {
        assertThat(adapter.revert(record(prev = ALL, new = LTE_NR), REVERT_TXN)).isInstanceOf(RevertResult.NothingToRevert::class.java)
        bridge.mode = LTE
        val third = adapter.revert(record(prev = ALL, new = LTE_NR), REVERT_TXN)
        assertThat((third as RevertResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(bridge.writes).isEmpty()
    }

    // ---------------------------------------------------------------------------------------------
    // Codec

    @Test
    fun `the response parser checks every length and refuses a repeated TLV`() {
        val ok = byteArrayOf(0x02, 4, 0, 0, 0, 0, 0, 0x11, 2, 0, 0x5C, 0)
        assertThat(SysSelPref.parseMode(ok)).isEqualTo(ModeReading.Mode(0x5C))
        assertThat(SysSelPref.parseMode(byteArrayOf(0x11, 9, 0, 1))).isInstanceOf(ModeReading.Unusable::class.java)
        assertThat(SysSelPref.parseMode(byteArrayOf(0x11, 2))).isInstanceOf(ModeReading.Unusable::class.java)
        assertThat(SysSelPref.parseMode(byteArrayOf(0x11, 2, 0, 1, 0, 0x11, 2, 0, 1, 0))).isInstanceOf(ModeReading.Unusable::class.java)
        assertThat(SysSelPref.parseMode(byteArrayOf(0x11, 1, 0, 1))).isInstanceOf(ModeReading.Unusable::class.java)
        assertThat(SysSelPref.parseMode(byteArrayOf(0x02, 4, 0, 1, 0, 3, 0))).isInstanceOf(ModeReading.Unusable::class.java)
        assertThat(SysSelPref.parseMode(ByteArray(0))).isInstanceOf(ModeReading.Unusable::class.java)
    }

    @Test
    fun `values and bits convert both ways and only sendable modes pass`() {
        assertThat(SysSelPref.bitsOf("5c00")).isEqualTo(0x5C)
        assertThat(SysSelPref.bitsOf("5c")).isNull()
        assertThat(SysSelPref.bitsOf("5C00")).isNull()
        assertThat(SysSelPref.bitsOf(null)).isNull()
        assertThat(SysSelPref.isSendable(LTE_NR)).isTrue()
        assertThat(SysSelPref.isSendable(0)).isFalse()
        assertThat(SysSelPref.isSendable(0x0003)).isFalse()
        assertThat(SysSelPref.isSendable(0x0110)).isFalse()
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers

    private fun assertRefused(result: PreflightResult, reason: RefuseReason) {
        assertThat(result).isInstanceOf(PreflightResult.Refused::class.java)
        assertThat((result as PreflightResult.Refused).reason).isEqualTo(reason)
    }

    private fun plan(previous: Int, next: Int) = Plan(
        target = target,
        previousValue = SysSelPref.valueOf(previous),
        previousAbsent = false,
        newValue = SysSelPref.valueOf(next),
        mechanism = QmiNasPreference.MECHANISM,
        risky = true,
    )

    private fun record(prev: Int, new: Int) = JournalRecord(
        txnId = TXN,
        featureId = target.featureId,
        actionId = target.featureId,
        mechanism = QmiNasPreference.MECHANISM,
        target = "device",
        sim = SimSlot.DEVICE,
        prevValue = SysSelPref.valueOf(prev),
        newValue = SysSelPref.valueOf(new),
        state = JournalState.COMMITTED,
        trigger = "test",
        begunMs = 1L,
        committedMs = 2L,
    )

    /** The bridge NAS client in memory: the guarded writer checks the expected mode and reads back. */
    private class FakeBridgeNas(var mode: Int) : QmiNasPort {
        class Sent(val msgId: Int, val tlvs: ByteArray, val expectPrev: ByteArray?, val txn: TxnId)

        val reads = mutableListOf<Int>()
        val writes = mutableListOf<Sent>()
        var unavailable = false
        var qmiError = false
        var cutResponse = false
        var throwOnRead = false
        var hangOnRead = false
        var hangOnWrite = false
        var ignoreWrites = false
        var readBack = true

        override suspend fun read(msgId: Int, tlvs: ByteArray): NasReply {
            reads += msgId
            check(!throwOnRead) { "read failed" }
            if (hangOnRead) awaitCancellation()
            if (unavailable) return NasReply.Unavailable("not connected")
            val result = if (qmiError) byteArrayOf(0x02, 4, 0, 1, 0, 0x30, 0) else byteArrayOf(0x02, 4, 0, 0, 0, 0, 0)
            val modeTlv = if (cutResponse) byteArrayOf(0x11, 2, 0) else byteArrayOf(0x11, 2, 0) + SysSelPref.bytesOf(mode)
            return NasReply.Tlvs(result + modeTlv)
        }

        override suspend fun write(msgId: Int, tlvs: ByteArray, expectPrev: ByteArray?, txn: TxnId): ControlResult {
            writes += Sent(msgId, tlvs, expectPrev, txn)
            if (hangOnWrite) awaitCancellation()
            if (expectPrev != null && !expectPrev.contentEquals(SysSelPref.bytesOf(mode))) return ControlResult.Refused(RefuseReason.PREV_MISMATCH, "prev")
            val next = (tlvs[3].toInt() and 0xFF) or ((tlvs[4].toInt() and 0xFF) shl 8)
            if (!ignoreWrites) mode = next
            return ControlResult.Done(if (readBack) SysSelPref.bytesOf(mode) else null)
        }
    }

    private companion object {
        const val LTE = SysSelPref.MODE_LTE
        const val LTE_NR = SysSelPref.MODE_LTE or SysSelPref.MODE_NR5G
        const val ALL = SysSelPref.MODE_GSM or SysSelPref.MODE_UMTS or SysSelPref.MODE_LTE or SysSelPref.MODE_NR5G
        val TXN = TxnId(51L)
        val REVERT_TXN = TxnId(52L)
    }
}
