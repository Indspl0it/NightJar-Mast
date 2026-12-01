package dev.nightjar.mast.ui.health

import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallUi
import dev.nightjar.mast.ui.health.state.lsposed.LsposedRowState
import dev.nightjar.mast.ui.health.vm.AccessUi
import dev.nightjar.mast.ui.health.vm.BlindCause
import dev.nightjar.mast.ui.health.vm.BootModuleAccess
import dev.nightjar.mast.ui.health.vm.CapabilitySourceKind
import dev.nightjar.mast.ui.health.vm.CapabilitySourceUi
import dev.nightjar.mast.ui.health.vm.FakeBaseStationUse
import dev.nightjar.mast.ui.health.vm.CoverageDayUi
import dev.nightjar.mast.ui.health.vm.CoverageKind
import dev.nightjar.mast.ui.health.vm.CoverageSpanUi
import dev.nightjar.mast.ui.health.vm.CoverageUi
import dev.nightjar.mast.ui.health.vm.HealthHeadline
import dev.nightjar.mast.ui.health.vm.HealthUiState
import dev.nightjar.mast.ui.health.vm.PartUi
import dev.nightjar.mast.ui.health.vm.ProblemUi
import dev.nightjar.mast.ui.health.vm.RestartUi
import dev.nightjar.mast.ui.health.vm.RootAccess
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Synthetic states of the Monitoring screen for tests. The clock is fixed, so no date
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

    /** The week of coverage. [blindToday] adds a modem restart gap today. */
    fun coverage(blindToday: Boolean = false, installedAtMs: Long? = null): CoverageUi {
        val days = (6 downTo 0).map { back ->
            val date = TODAY.minusDays(back.toLong())
            val start = DAY_START - back * DAY
            val end = if (back == 0) NOW else start + DAY
            val spans = when {
                back == 4 -> listOf(
                    CoverageSpanUi(start, start + 2 * HOUR, CoverageKind.SEEN),
                    CoverageSpanUi(start + 2 * HOUR, start + 7 * HOUR, CoverageKind.BLIND, BlindCause.BOOT_GAP),
                    CoverageSpanUi(start + 7 * HOUR, end, CoverageKind.SEEN),
                )
                back == 6 -> listOf(
                    CoverageSpanUi(start, start + 22 * HOUR, CoverageKind.SEEN),
                    CoverageSpanUi(start + 22 * HOUR, start + 23 * HOUR, CoverageKind.BLIND, BlindCause.UNKNOWN),
                    CoverageSpanUi(start + 23 * HOUR, end, CoverageKind.SEEN),
                )
                back == 0 && blindToday -> listOf(
                    CoverageSpanUi(start, start + 13 * HOUR + 40 * MINUTE, CoverageKind.SEEN),
                    CoverageSpanUi(start + 13 * HOUR + 40 * MINUTE, end, CoverageKind.BLIND, BlindCause.MODEM_RESTART),
                )
                installedAtMs != null && end <= installedAtMs -> listOf(CoverageSpanUi(start, end, CoverageKind.UNKNOWN))
                installedAtMs != null && start < installedAtMs -> listOf(
                    CoverageSpanUi(start, installedAtMs, CoverageKind.UNKNOWN),
                    CoverageSpanUi(installedAtMs, end, CoverageKind.SEEN),
                )
                else -> listOf(CoverageSpanUi(start, end, CoverageKind.SEEN))
            }
            CoverageDayUi(date, spans)
        }
        return CoverageUi(
            days = days,
            seenPercent = 96.0,
            blindMs = 6 * HOUR,
            zone = ZoneOffset.UTC,
            nowMs = NOW,
            measuredFromMs = installedAtMs,
        )
    }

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
        coverage = coverage(),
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
        coverage = coverage(blindToday = true),
        problems = listOf(CORRELATOR_STOPPED),
        parts = PARTS_LIVE.map { if (it.part == MonitoringPart.CORRELATOR) it.copy(state = SourceState.OFF) else it },
    )

    val NOT_WATCHING_STOPPED = LIVE.copy(
        headline = HealthHeadline.NOT_WATCHING,
        coverage = coverage(blindToday = true),
        monitoringSinceMs = null,
        modemData = SourceState.OFF,
        parts = listOf(
            PartUi(MonitoringPart.BRIDGE, SourceState.OFF),
            PartUi(MonitoringPart.MODEM_LOGS, SourceState.OFF),
            PartUi(MonitoringPart.STORE, SourceState.LIVE),
            PartUi(MonitoringPart.SERVICE, SourceState.LIVE),
        ),
    )

    val NOT_WATCHING_NO_ROOT = NOT_WATCHING_STOPPED.copy(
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

    val BOOT_GAP = listOf(TimeSpan(DAY_START - 4 * DAY + 2 * HOUR, DAY_START - 4 * DAY + 2 * HOUR + 4 * MINUTE))

    val NOT_ON_THIS_PHONE = LIVE.copy(
        parts = PARTS_LIVE.map { if (it.part == MonitoringPart.PROTECTION) it.copy(state = SourceState.NOT_AVAILABLE) else it },
        modemRefusals = listOf("nas_subscription_bind", "mdlog_ram_mount_refused", "some_new_request"),
        databaseKeyInSoftware = true,
        capabilitySources = listOf(
            CapabilitySourceUi(CapabilitySourceKind.ANDROID_RADIO, SourceState.LIVE),
            CapabilitySourceUi(CapabilitySourceKind.SECURITY_EVENTS, SourceState.NOT_AVAILABLE),
        ),
    )

    val BOOT_INSTALL_AVAILABLE = BootInstallUi(available = true)
}
