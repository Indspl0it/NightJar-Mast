package dev.nightjar.mast.dal.api.fakes.extra

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.fakes.FakeFault
import dev.nightjar.mast.dal.api.fakes.READ_BACK_MISMATCH_TEXT
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.SsPath
import dev.nightjar.mast.dal.api.provider.extra.SsService
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.ForwardingState
import org.junit.Test
import kotlin.test.assertFailsWith

class FakeSupplementaryServiceProviderTest {
    private val sim0 = SimSlot(0)
    private val txn = TxnId(1)

    // A masked synthetic target: the fake never holds a real number.
    private val forwarding = FakeSsEntry(active = true, targetMasked = "***0001")

    private fun ControlResult.reason(): RefuseReason = (this as ControlResult.Refused).reason

    @Test
    fun aServiceWithoutStateIsOff() = runTest {
        val ss = FakeSupplementaryServiceProvider()

        val state = ss.query(sim0, SsService.CFU, SsPath.CS_MMI)

        assertThat(state.result).isEqualTo(ForwardingState.Result.RESULT_OK)
        assertThat(state.active).isFalse()
        assertThat(state.target_masked).isEmpty()
        assertThat(state.service).isEqualTo(ForwardingState.Service.SERVICE_CFU)
        assertThat(state.path).isEqualTo(ForwardingState.Path.PATH_CS_MMI)
    }

    @Test
    fun anActiveForwardingShowsItsMaskedTarget() = runTest {
        val ss = FakeSupplementaryServiceProvider(initial = mapOf(sim0 to mapOf(SsService.CFU to forwarding)))

        val state = ss.query(sim0, SsService.CFU, SsPath.IMS_UT)

        assertThat(state.active).isTrue()
        assertThat(state.target_masked).isEqualTo("***0001")
        assertThat(state.path).isEqualTo(ForwardingState.Path.PATH_IMS_UT)
    }

    @Test
    fun anInactiveEntryHidesItsTarget() = runTest {
        val ss = FakeSupplementaryServiceProvider()
        ss.set(sim0, SsService.CFB, FakeSsEntry(active = false, targetMasked = "***0001"))

        assertThat(ss.query(sim0, SsService.CFB, SsPath.CS_MMI).target_masked).isEmpty()
    }

    @Test
    fun anUnsupportedPathAndAMissingSlotAreNeverReadAsOff() = runTest {
        val ss = FakeSupplementaryServiceProvider(
            sims = setOf(sim0),
            paths = mapOf(sim0 to setOf(SsPath.CS_MMI)),
        )

        assertThat(ss.query(sim0, SsService.CFU, SsPath.IMS_UT).result)
            .isEqualTo(ForwardingState.Result.RESULT_UNSUPPORTED)
        assertThat(ss.query(SimSlot(1), SsService.CFU, SsPath.CS_MMI).result)
            .isEqualTo(ForwardingState.Result.RESULT_ERROR)
    }

    @Test
    fun aQueryFaultGivesTheCannotTellResult() = runTest {
        val ss = FakeSupplementaryServiceProvider(initial = mapOf(sim0 to mapOf(SsService.CFU to forwarding)))
        ss.faults.failNext("query", FakeFault.Timeout)

        val state = ss.query(sim0, SsService.CFU, SsPath.CS_MMI)

        assertThat(state.result).isEqualTo(ForwardingState.Result.RESULT_ERROR)
        assertThat(state.active).isFalse()
        assertThat(ss.query(sim0, SsService.CFU, SsPath.CS_MMI).active).isTrue()
    }

    @Test
    fun aHangingQuerySuspendsUntilTheCallerGivesUp() = runTest {
        val ss = FakeSupplementaryServiceProvider()
        ss.faults.failNext("query", FakeFault.Hang)

        assertThat(withTimeoutOrNull(1_000L) { ss.query(sim0, SsService.CFU, SsPath.CS_MMI) }).isNull()
    }

    @Test
    fun deactivateTurnsTheServiceOff() = runTest {
        val ss = FakeSupplementaryServiceProvider(initial = mapOf(sim0 to mapOf(SsService.CFU to forwarding)))

        assertThat(ss.deactivate(sim0, SsService.CFU, txn)).isEqualTo(ControlResult.Done(readBack = null))
        assertThat(ss.entry(sim0, SsService.CFU).active).isFalse()
        assertThat(ss.callLog.methods()).containsExactly("deactivate")
    }

    @Test
    fun theGuardRefusesABadTxn() = runTest {
        val ss = FakeSupplementaryServiceProvider(initial = mapOf(sim0 to mapOf(SsService.CFU to forwarding)))

        assertThat(ss.deactivate(sim0, SsService.CFU, TxnId(0)).reason()).isEqualTo(RefuseReason.NO_TXN)
        assertThat(ss.entry(sim0, SsService.CFU)).isEqualTo(forwarding)
    }

    @Test
    fun aReadBackMismatchAppliesTheChangeAndFails() = runTest {
        val ss = FakeSupplementaryServiceProvider(initial = mapOf(sim0 to mapOf(SsService.CFU to forwarding)))
        ss.faults.failNext("deactivate", FakeFault.AppliedButReadBackDiffers())

        assertThat(ss.deactivate(sim0, SsService.CFU, txn)).isEqualTo(ControlResult.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(ss.entry(sim0, SsService.CFU).active).isFalse()
    }

    @Test
    fun otherFaultsLeaveTheStateUnchanged() = runTest {
        val ss = FakeSupplementaryServiceProvider(initial = mapOf(sim0 to mapOf(SsService.CFU to forwarding)))
        ss.faults.failNext("deactivate", FakeFault.Unsupported)
        assertThat(ss.deactivate(sim0, SsService.CFU, txn)).isEqualTo(ControlResult.Unsupported)

        ss.faults.failNext("deactivate", FakeFault.Failed("modem error"))
        assertThat(ss.deactivate(sim0, SsService.CFU, txn)).isEqualTo(ControlResult.Failed("modem error"))

        assertThat(ss.entry(sim0, SsService.CFU)).isEqualTo(forwarding)
    }

    @Test
    fun aMissingSlotIsNotAvailable() = runTest {
        val ss = FakeSupplementaryServiceProvider(sims = setOf(sim0))

        assertThat(ss.deactivate(SimSlot(1), SsService.CFU, txn).reason()).isEqualTo(RefuseReason.NOT_AVAILABLE)
    }

    @Test
    fun theDeviceWideSlotIsAProgrammingError() = runTest {
        val ss = FakeSupplementaryServiceProvider()

        assertFailsWith<IllegalArgumentException> { ss.query(SimSlot.DEVICE, SsService.CFU, SsPath.CS_MMI) }
        assertFailsWith<IllegalArgumentException> { ss.deactivate(SimSlot.DEVICE, SsService.CFU, txn) }
    }

    @Test
    fun theConstructorRejectsBadSettings() {
        assertFailsWith<IllegalArgumentException> { FakeSupplementaryServiceProvider(sims = setOf(SimSlot.DEVICE)) }
        assertFailsWith<IllegalArgumentException> {
            FakeSupplementaryServiceProvider(sims = setOf(sim0), initial = mapOf(SimSlot(1) to emptyMap()))
        }
    }

    @Test
    fun everyServiceAndPathHasAContractValue() {
        assertThat(SsService.entries.map { it.toProto() }.toSet()).hasSize(SsService.entries.size)
        assertThat(SsPath.entries.map { it.toProto() }.toSet()).hasSize(SsPath.entries.size)
    }
}
