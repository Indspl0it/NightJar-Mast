package dev.nightjar.mast.app.wiring.logupload

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.capabilities.ControlProfileFacts
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadInventory
import dev.nightjar.mast.enforcement.actions.disable_log_upload.PackageState
import dev.nightjar.mast.enforcement.actions.disable_log_upload.SettingNamespace
import dev.nightjar.mast.enforcement.actions.disable_log_upload.SettingRead
import dev.nightjar.mast.enforcement.actions.support.PackageChange
import dev.nightjar.mast.portability.Profiles
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootLogUploadDeviceTest {
    private class FakeShell : BridgeLauncher.RootShell {
        val scripts: MutableList<String> = mutableListOf()
        var reply: BridgeLauncher.ShellResult = BridgeLauncher.ShellResult(0, "")

        override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult {
            scripts += script
            return reply
        }
    }

    private val shell = FakeShell()

    private fun device(scheduler: TestCoroutineScheduler) =
        RootLogUploadDevice(shell, StandardTestDispatcher(scheduler))

    @Test
    fun `the package state comes from the state line`() = runTest {
        val device = device(testScheduler)
        shell.reply = BridgeLauncher.ShellResult(0, "NJ_STATE=disabled\n")

        assertThat(device.packageState("com.example.uploader")).isEqualTo(PackageState.DISABLED)
        assertThat(shell.scripts.single()).contains("pm path --user 0 com.example.uploader")

        shell.reply = BridgeLauncher.ShellResult(0, "")
        assertThat(device.packageState("com.example.uploader")).isNull()
    }

    @Test
    fun `a name, key or value that is not safe never reaches the shell`() = runTest {
        val device = device(testScheduler)

        assertThat(device.packageState("com.example;reboot")).isNull()
        assertThat(device.setPackageEnabled("bad name", enabled = false)).isEqualTo(PackageChange.FAILED)
        assertThat(device.readSetting(SettingNamespace.GLOBAL, "a b")).isEqualTo(SettingRead.Unknown)
        assertThat(device.writeSetting(SettingNamespace.GLOBAL, "bug_report", "0'; reboot; '")).isFalse()
        assertThat(device.writeSetting(SettingNamespace.GLOBAL, "bug_report", "line\nbreak")).isFalse()
        assertThat(shell.scripts).isEmpty()
    }

    @Test
    fun `a package change needs the new state line and exit code 0`() = runTest {
        val device = device(testScheduler)
        shell.reply = BridgeLauncher.ShellResult(0, "Package com.example.uploader new state: disabled-user\n")

        assertThat(device.setPackageEnabled("com.example.uploader", enabled = false)).isEqualTo(PackageChange.DONE)
        assertThat(shell.scripts.last()).startsWith("pm disable-user --user 0 com.example.uploader")

        shell.reply = BridgeLauncher.ShellResult(1, "Error\n")
        assertThat(device.setPackageEnabled("com.example.uploader", enabled = true)).isEqualTo(PackageChange.FAILED)
        assertThat(shell.scripts.last()).startsWith("pm enable --user 0 com.example.uploader")
    }

    @Test
    fun `a setting reads null as missing and writes in single quotes`() = runTest {
        val device = device(testScheduler)
        shell.reply = BridgeLauncher.ShellResult(0, "NJ_VALUE=null\n")
        assertThat(device.readSetting(SettingNamespace.GLOBAL, "bug_report")).isEqualTo(SettingRead.Value(null))

        shell.reply = BridgeLauncher.ShellResult(0, "NJ_VALUE=1\n")
        assertThat(device.readSetting(SettingNamespace.GLOBAL, "bug_report")).isEqualTo(SettingRead.Value("1"))

        shell.reply = BridgeLauncher.ShellResult(0, "")
        assertThat(device.writeSetting(SettingNamespace.GLOBAL, "bug_report", "0")).isTrue()
        assertThat(shell.scripts.last()).isEqualTo("settings put global bug_report '0'\n")
        assertThat(device.writeSetting(SettingNamespace.SYSTEM, "bug_report", null)).isTrue()
        assertThat(shell.scripts.last()).isEqualTo("settings delete system bug_report\n")

        shell.reply = BridgeLauncher.ShellResult(-1, "")
        assertThat(device.readSetting(SettingNamespace.GLOBAL, "bug_report")).isEqualTo(SettingRead.Unknown)
    }

    @Test
    fun `the reference profile lists the inventory and the generic profiles list none`() {
        val reference = Profiles.bundled(ProfileIds.ONEPLUS13_CPH2649).profile
        val inventory = ProfileLogUpload.of(reference)

        assertThat(inventory?.packages)
            .containsExactly("com.oplus.statistics.rom", "com.google.android.feedback").inOrder()
        assertThat(inventory?.settings?.map { it.item })
            .containsExactly("system/oplus_customize_cta_user_experience", "global/bug_report").inOrder()
        assertThat(ControlProfileFacts.of(reference).logUploadItems).isEqualTo(4)
        assertThat(ProfileLogUpload.of(Profiles.bundled(ProfileIds.GENERIC_QUALCOMM).profile)).isNull()
        assertThat(ProfileLogUpload.of(Profiles.bundled(ProfileIds.GENERIC_AOSP).profile)).isNull()
        assertThat(ControlProfileFacts.of(null).logUploadItems).isEqualTo(0)
    }

    @Test
    fun `profile entries that are not valid are skipped`() {
        val inventory = LogUploadInventory.fromProfileTexts(
            packages = listOf("com.example.uploader", "not a package", "com.example.uploader"),
            settings = listOf("global/bug_report=0", "nowhere/key=1", "global/=1", "secure/flag"),
        )

        assertThat(inventory?.packages).containsExactly("com.example.uploader")
        assertThat(inventory?.settings?.map { it.item }).containsExactly("global/bug_report")
        assertThat(LogUploadInventory.fromProfileTexts(emptyList(), listOf("bad"))).isNull()
    }
}
