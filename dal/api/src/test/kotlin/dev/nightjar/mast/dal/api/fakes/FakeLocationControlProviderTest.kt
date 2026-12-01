package dev.nightjar.mast.dal.api.fakes

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.LocationControl
import dev.nightjar.mast.dal.api.model.LocationControlState
import dev.nightjar.mast.dal.api.model.SuplConfig
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FakeLocationControlProviderTest {
    private val txn = TxnId(3)
    private val initial = LocationControlState(
        supl = SuplConfig(enabled = true, host = null, port = null, mode = SuplConfig.Mode.MS_BASED),
        xtraEnabled = true,
        lppEnabled = true,
        mdtDisabled = false,
        legacyKnobsHex = mapOf("pos_mode" to "01"),
    )

    private fun ControlResult.reason(): RefuseReason = (this as ControlResult.Refused).reason

    @Test
    fun changesUpdateTheState() = runTest {
        val location = FakeLocationControlProvider(initial)
        val supl = SuplConfig(enabled = false, host = "supl.example.org", port = 7275, mode = SuplConfig.Mode.BOTH)

        assertThat(location.setSupl(supl, txn)).isEqualTo(ControlResult.Done(null))
        assertThat(location.setXtra(false, txn)).isEqualTo(ControlResult.Done(null))
        assertThat(location.setLppEnabled(false, txn)).isEqualTo(ControlResult.Done(null))
        assertThat(location.setMdtDisabled(true, txn)).isEqualTo(ControlResult.Done(null))
        assertThat(location.setLegacyKnob("pos_mode", byteArrayOf(0x0A, -1), txn))
            .isEqualTo(ControlResult.Done(byteArrayOf(0x0A, -1)))

        assertThat(location.state()).isEqualTo(
            LocationControlState(
                supl = supl,
                xtraEnabled = false,
                lppEnabled = false,
                mdtDisabled = true,
                legacyKnobsHex = mapOf("pos_mode" to "0aff"),
            ),
        )
    }

    @Test
    fun unknownLegacySettingIsRefused() = runTest {
        val location = FakeLocationControlProvider(initial)
        assertThat(location.setLegacyKnob("not_exposed", byteArrayOf(1), txn).reason())
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        assertThat(location.currentState.legacyKnobsHex).containsExactly("pos_mode", "01")
    }

    @Test
    fun invalidTxnIsRefused() = runTest {
        val location = FakeLocationControlProvider(initial)
        assertThat(location.setXtra(false, TxnId(0)).reason()).isEqualTo(RefuseReason.NO_TXN)
        assertThat(location.setLegacyKnob("pos_mode", byteArrayOf(2), TxnId(0)).reason()).isEqualTo(RefuseReason.NO_TXN)
        assertThat(location.currentState).isEqualTo(initial)
    }

    @Test
    fun injectedFaultsGiveTheirResultAndChangeNothing() = runTest {
        val location = FakeLocationControlProvider(initial)
        location.faults.failNext("setXtra", FakeFault.Timeout)
        location.faults.failNext("setSupl", FakeFault.Unavailable)
        location.faults.failNext("setLegacyKnob", FakeFault.Failed("write error"))
        location.faults.failNext("setMdtDisabled", FakeFault.Unsupported)

        assertThat(location.setXtra(false, txn)).isEqualTo(ControlResult.Failed("timeout"))
        assertThat(
            location.setSupl(initial.supl!!.copy(enabled = false), txn).reason(),
        ).isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat(
            location.setLegacyKnob("pos_mode", byteArrayOf(2), txn),
        ).isEqualTo(ControlResult.Failed("write error"))
        assertThat(location.setMdtDisabled(true, txn)).isEqualTo(ControlResult.Unsupported)
        assertThat(location.currentState).isEqualTo(initial)
    }

    @Test
    fun stateFaultGivesTheCannotTellState() = runTest {
        val location = FakeLocationControlProvider(initial)
        location.faults.failNext("state", FakeFault.Unavailable)
        assertThat(location.state()).isEqualTo(LocationControlState(null, null, null, null))
        assertThat(location.state()).isEqualTo(initial)
    }

    @Test
    fun stateHangSuspendsUntilCancelled() = runTest {
        val location = FakeLocationControlProvider(initial)
        location.faults.failNext("state", FakeFault.Hang)
        val pending = async { location.state() }
        advanceUntilIdle()
        assertThat(pending.isActive).isTrue()
        pending.cancel()
    }

    @Test
    fun appliesLiveFollowsTheProfileSetAndIsRecorded() {
        val location = FakeLocationControlProvider(initial, liveControls = setOf(LocationControl.XTRA))
        assertThat(location.appliesLive(LocationControl.XTRA)).isTrue()
        assertThat(location.appliesLive(LocationControl.MDT)).isFalse()
        assertThat(location.callLog.callsTo("appliesLive").map { it.args.single() })
            .containsExactly(LocationControl.XTRA, LocationControl.MDT).inOrder()
    }

    @Test
    fun legacyValueIsCopiedAtCallTime() = runTest {
        val location = FakeLocationControlProvider(initial)
        val value = byteArrayOf(4)
        val result = location.setLegacyKnob("pos_mode", value, txn) as ControlResult.Done
        value[0] = 9
        result.readBack!![0] = 8
        assertThat(location.currentState.legacyKnobsHex["pos_mode"]).isEqualTo("04")
        assertThat((location.callLog.calls.single().args[1] as ByteArray).single()).isEqualTo(4.toByte())
    }

    @Test
    fun toLowerHexFormatsEachByteWithTwoDigits() {
        assertThat(byteArrayOf(0, 15, -128, 127).toLowerHex()).isEqualTo("000f807f")
        assertThat(ByteArray(0).toLowerHex()).isEmpty()
    }

    @Test
    fun readBackMismatchAppliesTheChangeAndFails() = runTest {
        val location = FakeLocationControlProvider(initial)
        location.faults.failNext("setLppEnabled", FakeFault.AppliedButReadBackDiffers())
        location.faults.failNext("setLegacyKnob", FakeFault.AppliedButReadBackDiffers(byteArrayOf(0x7F)))
        assertThat(location.setLppEnabled(false, txn)).isEqualTo(ControlResult.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(location.setLegacyKnob("pos_mode", byteArrayOf(2), txn))
            .isEqualTo(ControlResult.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(location.currentState.lppEnabled).isFalse()
        assertThat(location.currentState.legacyKnobsHex["pos_mode"]).isEqualTo("7f")
    }
}
