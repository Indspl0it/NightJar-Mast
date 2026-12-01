package dev.nightjar.mast.app.wiring.roottoggle

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

class RootSavedWifiTest {
    private val output = """
        Wifi is enabled
        Wifi is connected to "Home Net"
        WifiInfo: SSID: "Home Net", BSSID: 02:00:00:00:00:00
        NJ_LIST
        Network Id      SSID                         Security type
        0               Home Net                     wpa2-psk
        3               Cafe                         open
    """.trimIndent()

    @Test
    fun `the current and saved SSIDs are parsed`() {
        assertThat(RootSavedWifi.currentSsid(output)).isEqualTo("Home Net")
        assertThat(RootSavedWifi.savedSsids(output)).containsExactly("Home Net", "Cafe")
        assertThat(RootSavedWifi.currentSsid("Wifi is disabled\nNJ_LIST\n")).isNull()
    }

    @Test
    fun `a saved network is trusted and any other network is not`() = runTest {
        assertThat(RootSavedWifi(
            shell = object : BridgeLauncher.RootShell {
                override fun run(script: String, timeoutMs: Long) = BridgeLauncher.ShellResult(0, output)
            },
            io = StandardTestDispatcher(testScheduler),
        ).onTrustedWifi()).isTrue()

        val other = output.replace("connected to \"Home Net\"", "connected to \"Airport\"")
        assertThat(RootSavedWifi(
            shell = object : BridgeLauncher.RootShell {
                override fun run(script: String, timeoutMs: Long) = BridgeLauncher.ShellResult(0, other)
            },
            io = StandardTestDispatcher(testScheduler),
        ).onTrustedWifi()).isFalse()

        assertThat(RootSavedWifi(
            shell = object : BridgeLauncher.RootShell {
                override fun run(script: String, timeoutMs: Long) = BridgeLauncher.ShellResult(-1, "")
            },
            io = StandardTestDispatcher(testScheduler),
        ).onTrustedWifi()).isFalse()
    }
}
