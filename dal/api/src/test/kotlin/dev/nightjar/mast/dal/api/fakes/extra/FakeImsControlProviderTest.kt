package dev.nightjar.mast.dal.api.fakes.extra

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.fakes.FakeFault
import dev.nightjar.mast.dal.api.fakes.READ_BACK_MISMATCH_TEXT
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.VowifiMode
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.ImsStatus
import org.junit.Test
import kotlin.test.assertFailsWith

class FakeImsControlProviderTest {
    private val sim0 = SimSlot(0)
    private val txn = TxnId(1)
    private val done = ControlResult.Done(readBack = null)

    private fun ControlResult.reason(): RefuseReason = (this as ControlResult.Refused).reason

    @Test
    fun theDefaultStateIsRegisteredOnLteWithVolteAndVowifi() = runTest {
        val ims = FakeImsControlProvider()

        val status = ims.state(sim0)

        assertThat(status.registered).isTrue()
        assertThat(status.tech).isEqualTo(ImsStatus.Tech.TECH_LTE)
        assertThat(status.volte_enabled).isTrue()
        assertThat(status.vowifi_enabled).isTrue()
    }

    @Test
    fun trustedOnlyVowifiIsOnOnlyOnATrustedNetwork() = runTest {
        val ims = FakeImsControlProvider(initial = mapOf(sim0 to FakeImsState(vowifi = VowifiMode.TRUSTED_ONLY)))
        assertThat(ims.state(sim0).vowifi_enabled).isFalse()

        ims.setState(sim0, FakeImsState(vowifi = VowifiMode.TRUSTED_ONLY, wifiTrusted = true))
        assertThat(ims.state(sim0).vowifi_enabled).isTrue()
        assertThat(ims.state(sim0).wifi_trusted).isTrue()
    }

    @Test
    fun aFaultOrAMissingSlotGivesTheUnknownStatus() = runTest {
        val ims = FakeImsControlProvider(sims = setOf(sim0))
        ims.faults.failNext("state", FakeFault.Unavailable)

        assertThat(ims.state(sim0)).isEqualTo(FakeImsControlProvider.UNKNOWN_STATUS)
        assertThat(ims.state(SimSlot(1))).isEqualTo(FakeImsControlProvider.UNKNOWN_STATUS)
        assertThat(FakeImsControlProvider.UNKNOWN_STATUS.registered).isFalse()
    }

    @Test
    fun aHangingStateReadSuspendsUntilTheCallerGivesUp() = runTest {
        val ims = FakeImsControlProvider()
        ims.faults.failNext("state", FakeFault.Hang)

        assertThat(withTimeoutOrNull(1_000L) { ims.state(sim0) }).isNull()
    }

    @Test
    fun changesUpdateTheState() = runTest {
        val ims = FakeImsControlProvider()

        assertThat(ims.setVolte(sim0, false, txn)).isEqualTo(done)
        assertThat(ims.setVowifi(sim0, VowifiMode.OFF, txn)).isEqualTo(done)

        assertThat(ims.stateOf(sim0)?.volte).isFalse()
        assertThat(ims.stateOf(sim0)?.vowifi).isEqualTo(VowifiMode.OFF)
        assertThat(ims.state(sim0).vowifi_enabled).isFalse()
        assertThat(ims.stateOf(SimSlot(1))?.volte).isTrue()
    }

    @Test
    fun anInvalidTxnIsRefusedFirst() = runTest {
        val ims = FakeImsControlProvider()

        assertThat(ims.setVolte(sim0, false, TxnId(0)).reason()).isEqualTo(RefuseReason.NO_TXN)
        assertThat(ims.setVowifi(sim0, VowifiMode.OFF, TxnId(0)).reason()).isEqualTo(RefuseReason.NO_TXN)
    }

    @Test
    fun aReadBackMismatchAppliesTheChangeAndFails() = runTest {
        val ims = FakeImsControlProvider()
        ims.faults.failNext("setVolte", FakeFault.AppliedButReadBackDiffers())

        assertThat(ims.setVolte(sim0, false, txn)).isEqualTo(ControlResult.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(ims.stateOf(sim0)?.volte).isFalse()
    }

    @Test
    fun otherFaultsLeaveTheStateUnchanged() = runTest {
        val ims = FakeImsControlProvider()
        ims.faults.failNext("setVowifi", FakeFault.Timeout)

        assertThat(ims.setVowifi(sim0, VowifiMode.OFF, txn)).isInstanceOf(ControlResult.Failed::class.java)
        assertThat(ims.stateOf(sim0)?.vowifi).isEqualTo(VowifiMode.ON)
    }

    @Test
    fun aMissingSlotIsNotAvailable() = runTest {
        val ims = FakeImsControlProvider(sims = setOf(sim0))

        assertThat(ims.setVolte(SimSlot(1), false, txn).reason()).isEqualTo(RefuseReason.NOT_AVAILABLE)
    }

    @Test
    fun theDeviceWideSlotIsAProgrammingError() = runTest {
        val ims = FakeImsControlProvider()

        assertFailsWith<IllegalArgumentException> { ims.state(SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> { ims.setVolte(SimSlot.DEVICE, false, txn) }
        assertFailsWith<IllegalArgumentException> { ims.setState(SimSlot(5), FakeImsState()) }
        assertFailsWith<IllegalArgumentException> { FakeImsControlProvider(sims = setOf(SimSlot.DEVICE)) }
    }

    @Test
    fun everyCallIsRecorded() = runTest {
        val ims = FakeImsControlProvider()
        ims.state(sim0)
        ims.setVolte(sim0, false, txn)
        ims.setVowifi(sim0, VowifiMode.OFF, txn)

        assertThat(ims.callLog.methods()).containsExactly("state", "setVolte", "setVowifi").inOrder()
        assertThat(ims.callLog.txns()).containsExactly(txn, txn)
    }
}
