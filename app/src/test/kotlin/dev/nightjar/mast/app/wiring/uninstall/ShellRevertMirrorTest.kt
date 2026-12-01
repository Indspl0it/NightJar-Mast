package dev.nightjar.mast.app.wiring.uninstall

import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadDevice
import dev.nightjar.mast.enforcement.actions.disable_log_upload.PackageState
import dev.nightjar.mast.enforcement.actions.disable_log_upload.SettingNamespace
import dev.nightjar.mast.enforcement.actions.disable_log_upload.SettingRead
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.AgpsSettingPort
import dev.nightjar.mast.enforcement.actions.support.PackageChange
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.JournalMirror
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ShellRevertMirrorTest {

    private val sent = mutableListOf<JournalMirror.Entry>()
    private var failSend = false
    private val mirror = ShellRevertMirror { entry ->
        if (failSend) throw IOException("bridge down")
        sent += entry
    }

    private fun JournalMirror.Entry.prevText(): String = prev_bytes.utf8()

    // --- Packages ---------------------------------------------------------------------------------

    private class FakeLogDevice(
        var state: PackageState? = PackageState.ENABLED,
        var setting: SettingRead = SettingRead.Value("1"),
        var packageOk: Boolean = true,
    ) : LogUploadDevice {
        val calls = mutableListOf<String>()
        override suspend fun packageState(pkg: String): PackageState? = state
        override suspend fun setPackageEnabled(pkg: String, enabled: Boolean): PackageChange {
            calls += "pkg:$pkg:$enabled"
            return if (packageOk) PackageChange.DONE else PackageChange.FAILED
        }
        override suspend fun readSetting(namespace: SettingNamespace, key: String): SettingRead = setting
        override suspend fun writeSetting(namespace: SettingNamespace, key: String, value: String?): Boolean {
            calls += "set:${namespace.key}:$key:$value"
            return true
        }
    }

    @Test
    fun anEnabledPackageIsMirroredBeforeItIsDisabled() = runBlocking {
        val device = FakeLogDevice()
        val wrapped = RevertMirroringLogUploadDevice(device, mirror)

        assertTrue(wrapped.setPackageEnabled("com.example.logger", false).done)

        val entry = sent.single()
        assertEquals("package:com.example.logger", entry.target)
        assertEquals(EnforcementEvent.Phase.PHASE_APPLIED, entry.state)
        assertEquals(listOf("pkg:com.example.logger:false"), device.calls)
    }

    @Test
    fun aPackageThatTheUserDisabledBeforeIsNeverMirrored() = runBlocking {
        val wrapped = RevertMirroringLogUploadDevice(FakeLogDevice(state = PackageState.DISABLED), mirror)
        wrapped.setPackageEnabled("com.example.logger", false)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun enablingAPackageAgainRemovesItsEntryOnlyWhenTheCallWorked() = runBlocking {
        val failing = RevertMirroringLogUploadDevice(FakeLogDevice(packageOk = false), mirror)
        failing.setPackageEnabled("com.example.logger", true)
        assertTrue(sent.isEmpty())

        RevertMirroringLogUploadDevice(FakeLogDevice(), mirror).setPackageEnabled("com.example.logger", true)
        assertEquals(EnforcementEvent.Phase.PHASE_REVERTED, sent.single().state)
    }

    // --- Settings ---------------------------------------------------------------------------------

    @Test
    fun aSettingIsMirroredWithTheValueFromBeforeAndAbsentWhenItDidNotExist() = runBlocking {
        val device = FakeLogDevice(setting = SettingRead.Value("1"))
        val wrapped = RevertMirroringLogUploadDevice(device, mirror)
        wrapped.writeSetting(SettingNamespace.SECURE, "upload.flag", "0")
        assertEquals("setting:secure:upload.flag", sent.last().target)
        assertEquals("1", sent.last().prevText())
        assertEquals(false, sent.last().prev_absent)

        device.setting = SettingRead.Value(null)
        wrapped.writeSetting(SettingNamespace.GLOBAL, "other.flag", "0")
        assertEquals(true, sent.last().prev_absent)
    }

    @Test
    fun aSettingThatCannotBeReadIsStillWrittenWithoutAnEntry() = runBlocking {
        val device = FakeLogDevice(setting = SettingRead.Unknown)
        val wrapped = RevertMirroringLogUploadDevice(device, mirror)

        assertTrue(wrapped.writeSetting(SettingNamespace.SECURE, "upload.flag", "0"))
        assertTrue(sent.isEmpty())
        assertEquals(listOf("set:secure:upload.flag:0"), device.calls)
    }

    @Test
    fun aPackageWhoseStateCannotBeReadIsStillDisabledWithoutAnEntry() = runBlocking {
        val device = FakeLogDevice(state = null)
        val wrapped = RevertMirroringLogUploadDevice(device, mirror)

        assertTrue(wrapped.setPackageEnabled("com.example.logger", false).done)
        assertTrue(sent.isEmpty())
        assertEquals(listOf("pkg:com.example.logger:false"), device.calls)
    }

    @Test
    fun aPackageIsEnabledAgainEvenWhenItsStateCannotBeRead() = runBlocking {
        val device = FakeLogDevice(state = null)

        assertTrue(RevertMirroringLogUploadDevice(device, mirror).setPackageEnabled("com.example.logger", true).done)
        assertEquals(listOf("pkg:com.example.logger:true"), device.calls)
    }

    @Test
    fun writingTheStockValueBackRemovesTheEntryAndAChangeKeepsTheFirstValue() = runBlocking {
        mirror.settingChanging("global", "k", previous = "1", next = "0")
        mirror.settingChanging("global", "k", previous = "0", next = "2")
        assertEquals("0", sent.last().prevText())
        mirror.settingChanging("global", "k", previous = "2", next = "1")
        assertEquals(EnforcementEvent.Phase.PHASE_REVERTED, sent.last().state)
    }

    // --- A-GPS ------------------------------------------------------------------------------------

    private class FakeAgps(var current: Boolean?) : AgpsSettingPort {
        override suspend fun isEnabled(): Boolean? = current
        override suspend fun set(enabled: Boolean): ControlResult {
            current = enabled
            return ControlResult.Done(null)
        }
    }

    @Test
    fun theAgpsSettingIsMirroredAsOneOrZero() = runBlocking {
        val port = RevertMirroringAgpsPort(FakeAgps(current = true), mirror)
        port.set(false)
        assertEquals("setting:global:assisted_gps_enabled", sent.single().target)
        assertEquals("1", sent.single().prevText())
        port.set(true)
        assertEquals(EnforcementEvent.Phase.PHASE_REVERTED, sent.last().state)
    }

    @Test
    fun anUnreadableAgpsSettingIsStillChangedWithoutAnEntry() = runBlocking {
        val inner = FakeAgps(current = null)
        val port = RevertMirroringAgpsPort(inner, mirror)

        assertIs<ControlResult.Done>(port.set(true))
        assertTrue(sent.isEmpty())
        assertEquals(true, inner.current)
    }

    // --- Failures ---------------------------------------------------------------------------------

    @Test
    fun aBridgeThatDoesNotKeepTheEntryNeverStopsTheChange() = runBlocking {
        failSend = true
        val device = FakeLogDevice()
        assertTrue(RevertMirroringLogUploadDevice(device, mirror).setPackageEnabled("com.example.logger", false).done)
        assertEquals(listOf("pkg:com.example.logger:false"), device.calls)
    }

    @Test
    fun `an OEM setting sends only its first value, the stock value`() = runBlocking {
        val target = ShellRevertMirror.oemTarget("oplus_freezer", "dev.nightjar.mast")

        mirror.oemSettingChanging(target, "3_0")
        mirror.oemSettingChanging(target, "1_1")

        val entry = sent.single()
        assertEquals("oem:oplus_freezer:dev.nightjar.mast", entry.target)
        assertEquals("3_0", entry.prevText())
        assertEquals(EnforcementEvent.Phase.PHASE_APPLIED, entry.state)
    }
}
