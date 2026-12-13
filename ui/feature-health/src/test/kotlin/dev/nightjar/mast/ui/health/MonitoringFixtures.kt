package dev.nightjar.mast.ui.health

import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallUi
import dev.nightjar.mast.ui.health.state.lsposed.LsposedRowState
import dev.nightjar.mast.ui.health.vm.AccessUi
import dev.nightjar.mast.ui.health.vm.BootModuleAccess
import dev.nightjar.mast.ui.health.vm.CapabilitySourceKind
import dev.nightjar.mast.ui.health.vm.CapabilitySourceUi
import dev.nightjar.mast.ui.health.vm.FakeBaseStationUse
import dev.nightjar.mast.ui.health.vm.HealthHeadline
import dev.nightjar.mast.ui.health.vm.HealthUiState
import dev.nightjar.mast.ui.health.vm.PartUi
import dev.nightjar.mast.ui.health.vm.ProblemUi
import dev.nightjar.mast.ui.health.vm.RestartUi
import dev.nightjar.mast.ui.health.vm.RootAccess
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Synthetic states of the Monitoring screen for the screenshot tests. The clock is fixed, so no date
 * depends on the machine. Nothing here is real device data.
 */
internal object MonitoringFixtures {
    const val HOUR = 60L * 60 * 1000
    const val MINUTE = 60L * 1000
    const val DAY = 24 * HOUR

    /** Wednesday 25 November 2026. */
    val TODAY: LocalDate = LocalDate.of(2026, 11, 25)
    val DAY_START: Long = TODAY.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    val NOW: Long = DAY_START + 14 * HOUR + 2 * MINUTE

    val RESTARTS = listOf(
        RestartUi(atMs = DAY_START - DAY + 3 * HOUR + 12 * MINUTE, durationMs = 9_000, placeName = null, cause = "mss crashed, crash dump"),
        RestartUi(atMs = DAY_START - 2 * DAY + 22 * HOUR + 4 * MINUTE, durationMs = 14_000, placeName = "Office", cause = "mss restarted"),
        RestartUi(atMs = DAY_START - 3 * DAY + 21 * HOUR + 40 * MINUTE, durationMs = 0, placeName = null, cause = "mss crashed, 2 earlier restarts while NightJar was not running"),
    )

    /** The parts that a stock phone with the OEM profile reports, all live. */
    val PARTS_LIVE = listOf(
        PartUi(MonitoringPart.BRIDGE, SourceState.LIVE),
        PartUi(MonitoringPart.MODEM_LINK, SourceState.LIVE),
        PartUi(MonitoringPart.MODEM_LOGS, SourceState.LIVE),
        PartUi(MonitoringPart.CORRELATOR, SourceState.LIVE),
        PartUi(MonitoringPart.STORE, SourceState.LIVE),
        PartUi(MonitoringPart.CHECKS, SourceState.LIVE),
        PartUi(MonitoringPart.PROTECTION, SourceState.LIVE),
        PartUi(MonitoringPart.SERVICE, SourceState.LIVE),
    )

    val CAPABILITY_SOURCES_LIVE = listOf(
        CapabilitySourceUi(CapabilitySourceKind.ANDROID_RADIO, SourceState.LIVE),
        CapabilitySourceUi(CapabilitySourceKind.SECURITY_EVENTS, SourceState.LIVE),
    )

    val ACCESS_TWO_OF_THREE = AccessUi(RootAccess.GRANTED, BootModuleAccess.INSTALLED, LsposedRowState.NOT_ACTIVE)

    val LIVE = HealthUiState(
        headline = HealthHeadline.HEALTHY,
        modemData = SourceState.LIVE,
        restartsThisWeek = RESTARTS,
        batteryPercentPerDay = 1.4,
        storageBytes = 38_000_000L,
        monitoringSinceMs = DAY_START + 6 * HOUR + 41 * MINUTE,
        access = ACCESS_TWO_OF_THREE,
        parts = PARTS_LIVE,
        capabilitySources = CAPABILITY_SOURCES_LIVE,
        modemLogsEncrypted = true,
        canRestartMonitoring = true,
        canRestartModem = true,
        lsposedFeatureKeys = emptyList(),
        zone = ZoneOffset.UTC,
        nowMs = NOW,
    )

    /** LSPosed active: the fake base station row shows. */
    val LIVE_WITH_HOOK = LIVE.copy(
        access = AccessUi(RootAccess.GRANTED, BootModuleAccess.INSTALLED, LsposedRowState.ACTIVE),
        fakeBaseStations = FakeBaseStationUse(4, DAY_START - DAY + 14 * HOUR),
    )

    val CORRELATOR_STOPPED = ProblemUi(
        MonitoringPart.CORRELATOR,
        ProblemCause.STOPPED,
        DAY_START + 13 * HOUR + 40 * MINUTE,
        ProblemAction.RESTART_MONITORING,
    )

    val LIMITED = LIVE.copy(
        headline = HealthHeadline.DEGRADED,
        problems = listOf(CORRELATOR_STOPPED),
        parts = PARTS_LIVE.map { if (it.part == MonitoringPart.CORRELATOR) it.copy(state = SourceState.OFF) else it },
    )

    val BRIDGE_STOPPED = LIVE.copy(
        headline = HealthHeadline.DEGRADED,
        monitoringSinceMs = null,
        modemData = SourceState.OFF,
        parts = listOf(
            PartUi(MonitoringPart.BRIDGE, SourceState.OFF),
            PartUi(MonitoringPart.MODEM_LOGS, SourceState.OFF),
            PartUi(MonitoringPart.STORE, SourceState.LIVE),
            PartUi(MonitoringPart.SERVICE, SourceState.LIVE),
        ),
    )

    val NO_ROOT = BRIDGE_STOPPED.copy(
        problems = listOf(
            ProblemUi(MonitoringPart.ROOT, ProblemCause.NOT_GRANTED, DAY_START + 9 * HOUR, ProblemAction.GRANT_ROOT),
        ),
        access = AccessUi(RootAccess.NOT_GRANTED, BootModuleAccess.NOT_KNOWN, null),
        parts = listOf(PartUi(MonitoringPart.BRIDGE, SourceState.NOT_AVAILABLE)),
    )

    val SEVERAL_PROBLEMS = LIMITED.copy(
        problems = listOf(
            ProblemUi(MonitoringPart.BRIDGE, ProblemCause.STOPPED, DAY_START + 13 * HOUR + 10 * MINUTE, ProblemAction.RESTART_MONITORING),
            ProblemUi(MonitoringPart.MODEM_LINK, ProblemCause.LINK_DOWN, DAY_START + 12 * HOUR, ProblemAction.RESTART_MODEM),
            ProblemUi(MonitoringPart.STORE, ProblemCause.STOPPED, DAY_START - DAY + 22 * HOUR, ProblemAction.NONE),
            ProblemUi(MonitoringPart.CHECKS, ProblemCause.PARTLY_FAILING, DAY_START + 11 * HOUR, ProblemAction.RESTART_MONITORING),
        ),
    )

    val STARTING = HealthUiState(
        headline = HealthHeadline.STARTING,
        zone = ZoneOffset.UTC,
        nowMs = NOW,
        canRestartMonitoring = true,
        parts = listOf(PartUi(MonitoringPart.BRIDGE, SourceState.OFF)),
    )

    val NOT_KNOWN = HealthUiState(zone = ZoneOffset.UTC, nowMs = NOW)

    val NOT_AVAILABLE = HealthUiState(headline = HealthHeadline.NOT_AVAILABLE, zone = ZoneOffset.UTC, nowMs = NOW)

    val NOT_ON_THIS_PHONE = LIVE.copy(
        parts = PARTS_LIVE.map { if (it.part == MonitoringPart.PROTECTION) it.copy(state = SourceState.NOT_AVAILABLE) else it },
        modemRefusals = listOf("nas_subscription_bind", "mdlog_ram_mount_refused", "some_new_request"),
        databaseKeyInSoftware = true,
        capabilitySources = listOf(
            CapabilitySourceUi(CapabilitySourceKind.ANDROID_RADIO, SourceState.LIVE),
            CapabilitySourceUi(CapabilitySourceKind.SECURITY_EVENTS, SourceState.NOT_AVAILABLE),
        ),
    )

    /** A live phone whose OEM app freezer can pause monitoring with the screen off: no hook keeps NightJar out of it. */
    val OEM_FREEZER = LIVE.copy(oemFreezerLimit = true)

    /** The same phone after the freezer paused NightJar three times since app start. */
    val OEM_FREEZER_PAUSED = OEM_FREEZER.copy(oemFreezerPauses = 3)

    val BOOT_INSTALL_AVAILABLE = BootInstallUi(available = true)
}
