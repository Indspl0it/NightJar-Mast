package dev.nightjar.mast.app.wiring.detectioninputs

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import org.junit.Test

class WifiSsidClaimTest {

    @Test
    fun theClaimIsInTheCatalog() {
        assertThat(AppInputClaims.WIFI_SSID in CapabilityCatalog).isTrue()
    }

    @Test
    fun aWifiStatusFromTheRootShellMakesTheSsidAvailable() {
        val out = "Wifi is enabled\nWifi is connected to \"TestNet\"\nNJ_LIST\n"

        assertThat(AppInputClaims.wifiSsid(BridgeLauncher.ShellResult(0, out)).status)
            .isEqualTo(AvailabilityStatus.AVAILABLE)
    }

    @Test
    fun aShellThatRanWithoutStatusIsDegradedAndNoRootIsNotVerified() {
        assertThat(AppInputClaims.wifiSsid(BridgeLauncher.ShellResult(0, "")).status)
            .isEqualTo(AvailabilityStatus.DEGRADED)
        assertThat(AppInputClaims.wifiSsid(BridgeLauncher.ShellResult(-1, "")).status)
            .isEqualTo(AvailabilityStatus.UNVERIFIED)
        assertThat(AppInputClaims.wifiSsid(null).status).isEqualTo(AvailabilityStatus.UNVERIFIED)
    }
}
