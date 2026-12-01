package dev.nightjar.mast.dal.api.fakes.extra

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.fakes.FakeFault
import dev.nightjar.mast.dal.api.fakes.READ_BACK_MISMATCH_TEXT
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.DeviceReadResult
import dev.nightjar.mast.dal.api.provider.extra.EgressAction
import dev.nightjar.mast.dal.api.provider.extra.EgressNetwork
import dev.nightjar.mast.dal.api.provider.extra.EgressRule
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test

class FakeDeviceControlProviderTest {
    private val txn = TxnId(1)
    private val done = ControlResult.Done(readBack = null)
    private val block = EgressRule("com.example.app", EgressNetwork.MOBILE, EgressAction.BLOCK)

    private fun ControlResult.reason(): RefuseReason = (this as ControlResult.Refused).reason

    @Test
    fun readsReturnTheStoredSettings() = runTest {
        val device = FakeDeviceControlProvider(FakeDeviceSettings(firewallRules = listOf(block)))

        assertThat(device.firewallRules()).isEqualTo(DeviceReadResult.Known(listOf(block)))
        assertThat(device.gpsConfOverlay()).isEqualTo(DeviceReadResult.Known(emptyMap<String, String>()))
    }

    @Test
    fun aReadFaultGivesFailedAndAHangSuspends() = runTest {
        val device = FakeDeviceControlProvider()
        device.faults.failNext("firewallRules", FakeFault.Timeout)
        assertThat(device.firewallRules()).isInstanceOf(DeviceReadResult.Failed::class.java)

        device.faults.failNext("gpsConfOverlay", FakeFault.Hang)
        assertThat(withTimeoutOrNull(1_000L) { device.gpsConfOverlay() }).isNull()
    }

    @Test
    fun withoutTheBootModuleFirewallAndGnssAreUnsupported() = runTest {
        val device = FakeDeviceControlProvider(bootModule = false)

        assertThat(device.firewallRules()).isEqualTo(DeviceReadResult.Unsupported)
        assertThat(device.gpsConfOverlay()).isEqualTo(DeviceReadResult.Unsupported)
        assertThat(device.setFirewallRules(listOf(block), txn)).isEqualTo(ControlResult.Unsupported)
        assertThat(device.setGpsConfOverlay(mapOf("SUPL_MODE" to "0"), txn)).isEqualTo(ControlResult.Unsupported)
        assertThat(device.settings.firewallRules).isEmpty()
    }

    @Test
    fun badValuesAreRefusedAndChangeNothing() = runTest {
        val device = FakeDeviceControlProvider()

        assertThat(device.setFirewallRules(listOf(block.copy(packageName = " ")), txn).reason())
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        assertThat(device.setFirewallRules(listOf(block, block.copy(action = EgressAction.ALLOW)), txn).reason())
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        assertThat(
            device.setGpsConfOverlay(mapOf("bad key" to "1"), txn).reason(),
        ).isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        assertThat(device.setGpsConfOverlay(mapOf("SUPL_HOST" to "a\nb"), txn).reason())
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)

        assertThat(device.settings).isEqualTo(FakeDeviceSettings())
    }

    @Test
    fun validChangesApply() = runTest {
        val device = FakeDeviceControlProvider(FakeDeviceSettings(packages = mapOf("com.example.carrier" to true)))

        assertThat(device.setPackageEnabled("com.example.carrier", false, txn)).isEqualTo(done)
        assertThat(device.setBugReportUpload(false, txn)).isEqualTo(done)
        assertThat(device.setFirewallRules(listOf(block), txn)).isEqualTo(done)
        assertThat(device.setGpsConfOverlay(mapOf("SUPL_MODE" to "0"), txn)).isEqualTo(done)

        val s = device.settings
        assertThat(s.packages).containsExactly("com.example.carrier", false)
        assertThat(s.bugReportUpload).isFalse()
        assertThat(s.firewallRules).containsExactly(block)
        assertThat(s.gpsConfOverlay).containsExactly("SUPL_MODE", "0")
    }

    @Test
    fun anUninstalledPackageIsNotAvailable() = runTest {
        val device = FakeDeviceControlProvider()

        assertThat(
            device.setPackageEnabled("com.example.none", false, txn).reason(),
        ).isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat(device.settings.packages).isEmpty()
    }

    @Test
    fun theGuardRefusesABadTxnFirst() = runTest {
        val device = FakeDeviceControlProvider()

        assertThat(device.setBugReportUpload(false, TxnId(0)).reason()).isEqualTo(RefuseReason.NO_TXN)
    }

    @Test
    fun aReadBackMismatchAppliesTheChangeAndFails() = runTest {
        val device = FakeDeviceControlProvider()
        device.faults.failNext("setBugReportUpload", FakeFault.AppliedButReadBackDiffers())

        assertThat(device.setBugReportUpload(false, txn)).isEqualTo(ControlResult.Failed(READ_BACK_MISMATCH_TEXT))
        assertThat(device.settings.bugReportUpload).isFalse()
    }

    @Test
    fun otherFaultsLeaveTheSettingsUnchanged() = runTest {
        val device = FakeDeviceControlProvider()
        device.faults.failNext("setBugReportUpload", FakeFault.Refused(RefuseReason.NOT_AVAILABLE))

        assertThat(device.setBugReportUpload(false, txn).reason()).isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat(device.settings).isEqualTo(FakeDeviceSettings())
    }

    @Test
    fun theFakeKeepsItsOwnCopyOfTheInput() = runTest {
        val rules = mutableListOf(block)
        val device = FakeDeviceControlProvider()
        device.setFirewallRules(rules, txn)
        rules.clear()

        assertThat(device.settings.firewallRules).containsExactly(block)
    }
}
