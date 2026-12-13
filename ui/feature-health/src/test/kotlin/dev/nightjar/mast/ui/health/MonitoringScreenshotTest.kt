package dev.nightjar.mast.ui.health

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallPhase
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallUi
import dev.nightjar.mast.ui.health.state.lsposed.LsposedRowState
import dev.nightjar.mast.ui.health.detail.RestartsScreen
import dev.nightjar.mast.ui.health.ui.HealthScreen
import dev.nightjar.mast.ui.health.ui.LsposedGuideScreen
import dev.nightjar.mast.ui.health.ui.MonitoringActions
import dev.nightjar.mast.ui.health.vm.AccessUi
import dev.nightjar.mast.ui.health.vm.BootModuleAccess
import dev.nightjar.mast.ui.health.vm.FakeBaseStationUse
import dev.nightjar.mast.ui.health.vm.HealthUiState
import dev.nightjar.mast.ui.health.vm.MonitoringPage
import dev.nightjar.mast.ui.health.vm.RestartUi
import dev.nightjar.mast.ui.health.vm.RootAccess
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of every state of the Monitoring screen and its two pages (the restart list and the LSPosed
 * guide), each in the shared matrix (dark and light). The states are synthetic and the clock is fixed.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1800dp-xxhdpi")
class MonitoringScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, height: Int = 1800, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = height.dp) { content() }

    @Composable
    private fun screen(state: HealthUiState) = HealthScreen(state = state, actions = MonitoringActions())

    @Test fun live() = golden("monitoring_live") { screen(MonitoringFixtures.LIVE) }

    @Test
    fun liveAllAccess() = golden("monitoring_live_all_access") {
        screen(MonitoringFixtures.LIVE.copy(access = AccessUi(RootAccess.GRANTED, BootModuleAccess.INSTALLED, LsposedRowState.ACTIVE)))
    }

    @Test fun liveWithFakeBaseStations() = golden("monitoring_live_fake_base_stations") { screen(MonitoringFixtures.LIVE_WITH_HOOK) }

    @Test
    fun liveWithNoFakeBaseStation() = golden("monitoring_live_fake_base_stations_none") {
        screen(MonitoringFixtures.LIVE_WITH_HOOK.copy(fakeBaseStations = FakeBaseStationUse(0, null)))
    }

    @Test
    fun fakeBaseStationsHiddenWithoutTheHook() = golden("monitoring_live_fake_base_stations_hidden") {
        screen(MonitoringFixtures.LIVE.copy(fakeBaseStations = FakeBaseStationUse(4, MonitoringFixtures.DAY_START)))
    }

    @Test
    fun liveWithOemName() = golden("monitoring_live_oem_name") {
        screen(MonitoringFixtures.LIVE_WITH_HOOK.copy(oemName = "OnePlus"))
    }

    @Test fun limited() = golden("monitoring_limited") { screen(MonitoringFixtures.LIMITED) }

    @Test fun severalProblems() = golden("monitoring_problems_several", 2200) { screen(MonitoringFixtures.SEVERAL_PROBLEMS) }

    @Test
    fun modemRestartRefused() = golden("monitoring_problems_restart_refused", 2200) {
        screen(MonitoringFixtures.SEVERAL_PROBLEMS.copy(restartOutcome = RestartOutcome.CALL_ACTIVE))
    }

    @Test
    fun restartRunning() = golden("monitoring_problems_restart_busy", 2200) {
        screen(MonitoringFixtures.SEVERAL_PROBLEMS.copy(actionBusy = true))
    }

    @Test
    fun problemsWithoutRestartSource() = golden("monitoring_problems_no_restart_source") {
        screen(MonitoringFixtures.LIMITED.copy(canRestartMonitoring = false, canRestartModem = false))
    }

    @Test fun bridgeStopped() = golden("monitoring_bridge_stopped") { screen(MonitoringFixtures.BRIDGE_STOPPED) }

    @Test
    fun bridgeStoppedWithoutRestartSource() = golden("monitoring_bridge_stopped_no_start") {
        screen(MonitoringFixtures.BRIDGE_STOPPED.copy(canRestartMonitoring = false))
    }

    @Test fun noRoot() = golden("monitoring_no_root") { screen(MonitoringFixtures.NO_ROOT) }

    @Test fun starting() = golden("monitoring_starting", 1200) { screen(MonitoringFixtures.STARTING) }

    @Test fun notKnown() = golden("monitoring_not_known", 1200) { screen(MonitoringFixtures.NOT_KNOWN) }

    @Test fun notAvailable() = golden("monitoring_not_available", 1000) { screen(MonitoringFixtures.NOT_AVAILABLE) }

    @Test
    fun notOnThisPhone() = golden("monitoring_not_here") { screen(MonitoringFixtures.NOT_ON_THIS_PHONE) }

    @Test
    fun oemFreezerLimit() = golden("monitoring_oem_freezer_limit", 2200) { screen(MonitoringFixtures.OEM_FREEZER) }

    @Test
    fun oemFreezerPaused() = golden("monitoring_oem_freezer_paused", 2200) { screen(MonitoringFixtures.OEM_FREEZER_PAUSED) }

    @Test
    fun noRestartList() = golden("monitoring_no_restart_list") {
        screen(MonitoringFixtures.LIVE.copy(restartsThisWeek = null, batteryPercentPerDay = null, storageBytes = null))
    }

    @Test
    fun bootModuleReady() = golden("monitoring_boot_install") {
        screen(bootState(BootInstallUi(available = true)))
    }

    @Test
    fun bootModuleRunning() = golden("monitoring_boot_running") {
        screen(bootState(BootInstallUi(true, BootInstallPhase.Running)))
    }

    @Test
    fun bootModuleInstalledRestart() = golden("monitoring_boot_installed") {
        screen(bootState(BootInstallUi(true, BootInstallPhase.Installed(restartNeeded = true))))
    }

    @Test
    fun bootModuleFailed() = golden("monitoring_boot_failed") {
        screen(bootState(BootInstallUi(true, BootInstallPhase.Failed("No root manager"))))
    }

    @Test
    fun bootModuleInstallerMissing() = golden("monitoring_boot_no_installer") {
        screen(bootState(BootInstallUi(available = false)))
    }

    private fun bootState(install: BootInstallUi) = MonitoringFixtures.LIVE.copy(
        access = AccessUi(RootAccess.GRANTED, BootModuleAccess.NOT_INSTALLED, null),
        bootInstall = install,
    )

    @Test
    fun restarts() = golden("monitoring_restarts", 1800) { restartsPage(MonitoringFixtures.RESTARTS) }

    @Test fun restartsEmpty() = golden("monitoring_restarts_empty", 900) { restartsPage(emptyList()) }

    @Test fun restartsNotKnown() = golden("monitoring_restarts_not_known", 900) { restartsPage(null) }

    @Test
    fun restartsLong() = golden("monitoring_restarts_long", 4200) {
        val many = (1..52).map { i ->
            RestartUi(
                atMs = MonitoringFixtures.NOW - i * 3 * MonitoringFixtures.HOUR,
                durationMs = i * 1_000L,
                placeName = if (i % 5 == 0) "Office" else null,
            )
        }
        restartsPage(many)
    }

    @Composable
    private fun restartsPage(restarts: List<RestartUi>?) = RestartsScreen(
        state = MonitoringFixtures.LIVE.copy(page = MonitoringPage.RESTARTS, restartsThisWeek = restarts),
        actions = MonitoringActions(),
    )

    @Composable
    private fun guide(row: LsposedRowState?, keys: List<String>? = emptyList()) = LsposedGuideScreen(
        state = MonitoringFixtures.LIVE.copy(
            page = MonitoringPage.LSPOSED_GUIDE,
            access = MonitoringFixtures.ACCESS_TWO_OF_THREE.copy(lsposed = row),
            lsposedFeatureKeys = keys,
        ),
        actions = MonitoringActions(),
    )

    @Test fun guideNotActive() = golden("monitoring_guide_not_active", 1700) { guide(LsposedRowState.NOT_ACTIVE) }

    @Test fun guideNotKnown() = golden("monitoring_guide_not_known", 1700) { guide(null) }

    @Test fun guidePartly() = golden("monitoring_guide_partly", 1700) { guide(LsposedRowState.DEGRADED) }

    @Test fun guideStarting() = golden("monitoring_guide_starting", 1700) { guide(LsposedRowState.STARTING) }

    @Test fun guideActive() = golden("monitoring_guide_active", 1700) { guide(LsposedRowState.ACTIVE) }

    @Test
    fun guideWithFeatures() = golden("monitoring_guide_features", 1900) {
        // The keys are names of strings that exist in this module, so the list has rows in the test.
        guide(LsposedRowState.NOT_ACTIVE, keys = listOf("part_hook", "part_checks", "part_protection"))
    }

    @Test fun guideFeaturesLoading() = golden("monitoring_guide_features_loading", 1700) { guide(LsposedRowState.NOT_ACTIVE, keys = null) }
}
