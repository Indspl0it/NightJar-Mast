package dev.nightjar.mast.dal.api.fakes

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.BandPreference
import dev.nightjar.mast.dal.api.model.NetTypeReason
import dev.nightjar.mast.dal.api.model.NetTypeSet
import dev.nightjar.mast.dal.api.model.RadioPowerState
import dev.nightjar.mast.dal.api.model.TransparencyState
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NetType
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class FakeRadioPolicyProviderTest {
    private val sim0 = SimSlot(0)
    private val txn = TxnId(1)

    // Synthetic test cell on the test network 001-01.
    private val cell = CellKey(net_type = NetType.NET_TYPE_GSM, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 1L)

    private fun ControlResult.reason(): RefuseReason = (this as ControlResult.Refused).reason

    @Test
    fun allowedNetTypesIsTheIntersectionOfAllLayers() = runTest {
        val radio = FakeRadioPolicyProvider()
        assertThat(radio.allowedNetTypes(sim0).types).isEqualTo(FakeRadioPolicyProvider.ALL_NET_TYPES)

        val no2g = NetTypeSet(FakeRadioPolicyProvider.ALL_NET_TYPES - NetType.NET_TYPE_GSM)
        val lteOnly = NetTypeSet(setOf(NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM))
        assertThat(
            radio.setAllowedNetTypes(sim0, no2g, NetTypeReason.ENABLE_2G, txn),
        ).isEqualTo(ControlResult.Done(null))
        assertThat(radio.setAllowedNetTypes(sim0, lteOnly, NetTypeReason.USER, txn)).isEqualTo(ControlResult.Done(null))

        assertThat(radio.allowedNetTypes(sim0).types).containsExactly(NetType.NET_TYPE_LTE)
        assertThat(radio.netTypeLayer(sim0, NetTypeReason.ENABLE_2G)).isEqualTo(no2g)
        assertThat(radio.netTypeLayer(sim0, NetTypeReason.CARRIER)).isNull()
        assertThat(radio.allowedNetTypes(SimSlot(1)).types).isEqualTo(FakeRadioPolicyProvider.ALL_NET_TYPES)
    }

    @Test
    fun everyChangeChecksTheTxnFirst() = runTest {
        val radio = FakeRadioPolicyProvider()
        val bad = TxnId(0)
        val results = listOf(
            radio.setAllowedNetTypes(sim0, NetTypeSet(setOf(NetType.NET_TYPE_LTE)), NetTypeReason.USER, bad),
            radio.setNullCipherAllowed(false, bad),
            radio.setTransparency(identifierDisclosure = true, securityAlgorithms = true, txn = bad),
            radio.setN1Mode(sim0, false, bad),
            radio.setBandPreference(sim0, BandPreference(lteBands = setOf(3)), bad),
            radio.setAirplaneMode(true, bad),
            radio.requestReselection(sim0, bad),
            radio.avoidCell(sim0, cell, 1.minutes, bad),
            radio.clearAvoidCell(sim0, cell, bad),
            radio.restartModem(bad),
        )
        assertThat(results.map { it.reason() }.toSet()).containsExactly(RefuseReason.NO_TXN)
        assertThat(radio.callLog.txns()).hasSize(10)
    }

    @Test
    fun simpleControlsChangeAndReadBack() = runTest {
        val radio = FakeRadioPolicyProvider()
        radio.setNullCipherAllowed(false, txn)
        radio.setTransparency(identifierDisclosure = true, securityAlgorithms = true, txn = txn)
        radio.setN1Mode(sim0, false, txn)
        radio.setBandPreference(sim0, BandPreference(lteBands = setOf(3, 7)), txn)
        radio.setAirplaneMode(true, txn)
        radio.restartModem(txn)

        assertThat(radio.nullCipherAllowed()).isFalse()
        assertThat(
            radio.transparency(),
        ).isEqualTo(TransparencyState(identifierDisclosure = true, securityAlgorithms = true))
        assertThat(radio.n1Mode(sim0)).isFalse()
        assertThat(radio.n1Mode(SimSlot(1))).isTrue()
        assertThat(radio.bandPreference(sim0).lteBands).containsExactly(3, 7)
        assertThat(radio.bandPreference(SimSlot(1))).isEqualTo(BandPreference.UNRESTRICTED)
        assertThat(radio.radioPower()).isEqualTo(RadioPowerState.AIRPLANE_MODE)
        assertThat(radio.restartCount).isEqualTo(1)
        radio.setAirplaneMode(false, txn)
        assertThat(radio.radioPower()).isEqualTo(RadioPowerState.ON)
    }

    @Test
    fun configurableRefusedAndFailedResultsChangeNothing() = runTest {
        val radio = FakeRadioPolicyProvider()
        radio.faults.failNext("setNullCipherAllowed", FakeFault.Refused(RefuseReason.NOT_AVAILABLE))
        radio.faults.failNext("setN1Mode", FakeFault.Failed("modem error"))
        radio.faults.failNext("setAirplaneMode", FakeFault.Timeout)
        radio.faults.failAlways("restartModem", FakeFault.Unsupported)

        assertThat(radio.setNullCipherAllowed(false, txn).reason()).isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat(radio.setN1Mode(sim0, false, txn)).isEqualTo(ControlResult.Failed("modem error"))
        assertThat(radio.setAirplaneMode(true, txn)).isEqualTo(ControlResult.Failed("timeout"))
        assertThat(radio.restartModem(txn)).isEqualTo(ControlResult.Unsupported)
        assertThat(radio.restartModem(txn)).isEqualTo(ControlResult.Unsupported)

        assertThat(radio.nullCipherAllowed()).isTrue()
        assertThat(radio.n1Mode(sim0)).isTrue()
        assertThat(radio.radioPower()).isEqualTo(RadioPowerState.ON)
        assertThat(radio.restartCount).isEqualTo(0)
    }

    @Test
    fun readFaultsGiveCannotTellValuesOrThrow() = runTest {
        val radio = FakeRadioPolicyProvider()
        radio.faults.failNext("nullCipherAllowed", FakeFault.Timeout)
        radio.faults.failNext("transparency", FakeFault.Unavailable)
        radio.faults.failNext("n1Mode", FakeFault.Unavailable)
        radio.faults.failNext("radioPower", FakeFault.Failed())
        radio.faults.failNext("allowedNetTypes", FakeFault.Timeout)
        radio.faults.failNext("bandPreference", FakeFault.Unavailable)

        assertThat(radio.nullCipherAllowed()).isNull()
        assertThat(radio.transparency()).isEqualTo(TransparencyState(null, null))
        assertThat(radio.n1Mode(sim0)).isNull()
        assertThat(radio.radioPower()).isEqualTo(RadioPowerState.UNKNOWN)
        assertFailsWith<FakeFaultException> { radio.allowedNetTypes(sim0) }
        assertFailsWith<FakeFaultException> { radio.bandPreference(sim0) }
    }

    @Test
    fun missingSlotIsNotAvailableAndDeviceSlotIsAProgrammingError() = runTest {
        val radio = FakeRadioPolicyProvider(sims = setOf(sim0))
        val missing = SimSlot(1)
        assertThat(radio.setN1Mode(missing, false, txn).reason()).isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat(radio.n1Mode(missing)).isNull()
        assertFailsWith<FakeFaultException> { radio.allowedNetTypes(missing) }
        assertFailsWith<IllegalArgumentException> { radio.setN1Mode(SimSlot.DEVICE, false, txn) }
        assertFailsWith<IllegalArgumentException> { radio.allowedNetTypes(SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> { FakeRadioPolicyProvider(sims = setOf(SimSlot.DEVICE)) }
    }

    @Test
    fun avoidedCellsExpireAndCanBeCleared() = runTest {
        var now = 1_000L
        val radio = FakeRadioPolicyProvider(clockMs = { now })
        radio.avoidCell(sim0, cell, 30.seconds, txn)
        assertThat(radio.avoidedCells(sim0)).containsExactly(cell, 31_000L)
        now = 31_000L
        assertThat(radio.avoidedCells(sim0)).isEmpty()

        radio.avoidCell(sim0, cell, 30.seconds, txn)
        radio.clearAvoidCell(sim0, cell, txn)
        assertThat(radio.avoidedCells(sim0)).isEmpty()
        // Clearing a cell that is not avoided is done and changes nothing.
        assertThat(radio.clearAvoidCell(sim0, cell, txn)).isEqualTo(ControlResult.Done(null))
    }

    @Test
    fun avoidCellRejectsDurationsThatAreNotPositiveAndFinite() = runTest {
        val radio = FakeRadioPolicyProvider()
        assertFailsWith<IllegalArgumentException> { radio.avoidCell(sim0, cell, Duration.ZERO, txn) }
        assertFailsWith<IllegalArgumentException> { radio.avoidCell(sim0, cell, Duration.INFINITE, txn) }
    }

    @Test
    fun avoidCellNearTheEndOfTimeDoesNotOverflow() = runTest {
        val radio = FakeRadioPolicyProvider(clockMs = { Long.MAX_VALUE - 1 })
        radio.avoidCell(sim0, cell, 1.minutes, txn)
        assertThat(radio.avoidedCells(sim0)).containsExactly(cell, Long.MAX_VALUE)
    }

    @Test
    fun everyCallIsRecordedInOrder() = runTest {
        val radio = FakeRadioPolicyProvider()
        radio.radioPower()
        radio.setAirplaneMode(true, TxnId(5))
        assertThat(radio.callLog.methods()).containsExactly("radioPower", "setAirplaneMode").inOrder()
        assertThat(radio.callLog.callsTo("setAirplaneMode").single().args).containsExactly(true, TxnId(5)).inOrder()
    }

    @Test
    fun readBackMismatchAppliesTheChangeAndFails() = runTest {
        val radio = FakeRadioPolicyProvider()
        radio.faults.failNext("setNullCipherAllowed", FakeFault.AppliedButReadBackDiffers())
        radio.faults.failNext("setAllowedNetTypes", FakeFault.AppliedButReadBackDiffers())
        val lteOnly = NetTypeSet(setOf(NetType.NET_TYPE_LTE))
        assertThat(radio.setNullCipherAllowed(false, txn)).isEqualTo(ControlResult.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(radio.setAllowedNetTypes(sim0, lteOnly, NetTypeReason.USER, txn))
            .isEqualTo(ControlResult.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(radio.nullCipherAllowed()).isFalse()
        assertThat(radio.allowedNetTypes(sim0)).isEqualTo(lteOnly)
    }

    @Test
    fun originalLayersMustNameKnownSims() {
        val layer = mapOf(NetTypeReason.USER to NetTypeSet(setOf(NetType.NET_TYPE_LTE)))
        assertFailsWith<IllegalArgumentException> {
            FakeRadioPolicyProvider(netTypeLayers = mapOf(SimSlot(4) to layer))
        }
    }
}
