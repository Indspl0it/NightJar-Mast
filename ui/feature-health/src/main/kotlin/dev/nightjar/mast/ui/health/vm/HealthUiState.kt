package dev.nightjar.mast.ui.health.vm

import dev.nightjar.mast.core.api.read.Coverage
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.ModemRestart
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallUi
import dev.nightjar.mast.ui.health.state.lsposed.LsposedRowState
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.floor

/** The header word of the Monitoring screen. It is about monitoring only, never about threats. */
enum class HealthHeadline {
    /** Monitoring is live. */
    HEALTHY,

    /** Monitoring works with part of its sources, or a source that should run is stopped. */
    DEGRADED,

    /** Monitoring is starting. */
    STARTING,

    /** A health source is bound, but it gave no state (not yet, or an error). */
    UNKNOWN,

    /** No health source is bound in this build. */
    NOT_AVAILABLE,
}

/** The data sources that the capability registry proves, as the Sources list shows them. */
enum class CapabilitySourceKind { ANDROID_RADIO, SECURITY_EVENTS }

/** One capability-backed data source and its state. */
data class CapabilitySourceUi(val kind: CapabilitySourceKind, val state: SourceState)

/** The fake base station reports of the OEM modem check: how many in the last 7 days and when the latest came. */
data class FakeBaseStationUse(val count: Int, val latestMs: Long?) {
    init {
        require(count >= 0) { "A count cannot be negative: $count" }
    }
}

/** One modem restart (crash), for the restarts row and the crash list. */
data class RestartUi(val atMs: Long, val durationMs: Long, val placeName: String?, val cause: String? = null)

/** The pages of the Monitoring screen. The pages have no route: the screen keeps the page in its state. */
enum class MonitoringPage {
    /** The Monitoring screen. */
    MAIN,

    /** The list of modem restarts of the last 7 days. */
    RESTARTS,

    /** The LSPosed install guide. */
    LSPOSED_GUIDE,
}

/**
 * One proved problem of a part of monitoring, as the Problems block shows it.
 *
 * @property sinceMs When the problem began, in epoch milliseconds.
 * @property action The one action to offer for the problem.
 */
data class ProblemUi(
    val part: MonitoringPart,
    val cause: ProblemCause,
    val sinceMs: Long,
    val action: ProblemAction,
)

/** Whether NightJar has root. [NOT_KNOWN] is neutral: it is never a fault. */
enum class RootAccess { GRANTED, NOT_GRANTED, NOT_KNOWN }

/** Whether the boot module is installed. [NOT_KNOWN] is neutral: it is never a fault. */
enum class BootModuleAccess { INSTALLED, NOT_INSTALLED, NOT_KNOWN }

/**
 * The three steps of access. Root is needed. The boot module and LSPosed are optional.
 *
 * @property lsposed The LSPosed plug-in state, or null when the state is not known.
 */
data class AccessUi(
    val root: RootAccess = RootAccess.NOT_KNOWN,
    val bootModule: BootModuleAccess = BootModuleAccess.NOT_KNOWN,
    val lsposed: LsposedRowState? = null,
) {
    /** How many of the three steps are done. */
    val doneCount: Int
        get() = listOf(
            root == RootAccess.GRANTED,
            bootModule == BootModuleAccess.INSTALLED,
            lsposed == LsposedRowState.ACTIVE,
        ).count { it }
}

/**
 * The state of one part of monitoring that has a source row. [SourceState.NOT_AVAILABLE] puts the
 * part in the "Not on this phone" group. Unknown is neutral.
 */
data class PartUi(val part: MonitoringPart, val state: SourceState)

/**
 * The Monitoring screen state. It has no threat verdict: health and threats are separate lanes.
 *
 * @property modemData The modem data source state, or null when no health source gave one.
 * @property restartsThisWeek Modem restarts in the last 7 days, newest first, or null when unknown.
 * @property batteryPercentPerDay Battery use per day, or null when unknown.
 * @property storageBytes The space that NightJar data uses, or null when no source gave it.
 * @property page The page that the screen shows.
 * @property problems The proved problems, each part at most once. A user-stopped bridge has none.
 * @property monitoringSinceMs When monitoring started, or null when it has not started.
 * @property access The three steps of access.
 * @property parts The parts that have a source row, in part order.
 * @property bootInstall The state of the boot module install.
 * @property modemRefusals The request codes that this phone's modem refuses, each once. The screen
 *   shows a plain sentence for each code, never the code.
 * @property modemLogsEncrypted True when the device profile says that message contents are
 *   encrypted in the modem logs of this phone.
 * @property databaseKeyInSoftware True when the Keystore says that the database key is kept in
 *   software on this phone. The screen then says so in the limit line.
 * @property oemFreezerLimit True when the device profile says that an OEM app freezer can pause NightJar with the
 *   screen off, and the hook that keeps NightJar out of it is not installed. The screen then states the limit with
 *   the action that opens the app settings. It is neutral: never a problem, never a reason for "Limited".
 * @property oemFreezerPauses How often the OEM app freezer paused NightJar since the app started: the bridge ended a
 *   session because the app read nothing. The limit line names it when it is above 0.
 * @property lsposedFeatureKeys The string keys of the features that the LSPosed plug-in adds, or null
 *   while the list loads.
 * @property canRestartMonitoring True when the app can restart the bridge.
 * @property canRestartModem True when the app can restart the modem.
 * @property actionBusy True while a restart runs. A tap on a restart then does nothing.
 * @property restartOutcome How the last modem restart ended, or null when none ran.
 * @property zone The zone of the clock times on the screen.
 * @property nowMs The current time. The screen uses it to say "today" and the weekday.
 */
data class HealthUiState(
    val headline: HealthHeadline = HealthHeadline.UNKNOWN,
    val modemData: SourceState? = null,
    val restartsThisWeek: List<RestartUi>? = null,
    /** The fake base station reports of the OEM modem check in the last 7 days. Null when not known or not shown. */
    val fakeBaseStations: FakeBaseStationUse? = null,
    /** The name of the phone OEM for the OEM features heading, or null when Android does not say. */
    val oemName: String? = null,
    /** Android radio and radio security events, from the capability registry. Empty when there is no registry. */
    val capabilitySources: List<CapabilitySourceUi> = emptyList(),
    val batteryPercentPerDay: Double? = null,
    val storageBytes: Long? = null,
    val page: MonitoringPage = MonitoringPage.MAIN,
    val problems: List<ProblemUi> = emptyList(),
    val monitoringSinceMs: Long? = null,
    val access: AccessUi = AccessUi(),
    val parts: List<PartUi> = emptyList(),
    val bootInstall: BootInstallUi = BootInstallUi(),
    val modemRefusals: List<String> = emptyList(),
    val modemLogsEncrypted: Boolean = false,
    val databaseKeyInSoftware: Boolean = false,
    val oemFreezerLimit: Boolean = false,
    val oemFreezerPauses: Long = 0L,
    val lsposedFeatureKeys: List<String>? = null,
    val canRestartMonitoring: Boolean = false,
    val canRestartModem: Boolean = false,
    val actionBusy: Boolean = false,
    val restartOutcome: RestartOutcome? = null,
    val zone: ZoneId = ZoneOffset.UTC,
    val nowMs: Long = 0L,
)

/** The headline for [status]. [feedBound] is false when the build has no health source. */
fun healthHeadline(status: HealthStatus?, feedBound: Boolean): HealthHeadline = when {
    !feedBound -> HealthHeadline.NOT_AVAILABLE
    status == null -> HealthHeadline.UNKNOWN
    else -> when (status.monitoring) {
        MonitoringState.LIVE -> HealthHeadline.HEALTHY
        MonitoringState.DEGRADED, MonitoringState.BLIND -> HealthHeadline.DEGRADED
        MonitoringState.STARTING -> HealthHeadline.STARTING
    }
}

/** Restarts in the 7 days before [nowMs], newest first. */
fun restartsThisWeek(restarts: List<ModemRestart>, nowMs: Long): List<RestartUi> =
    restarts
        .filter { it.atMs in (nowMs - WEEK_MS)..nowMs }
        .sortedByDescending { it.atMs }
        .map { RestartUi(
            it.atMs,
            it.durationMs,
            it.placeName?.trim()?.takeIf(String::isNotEmpty),
            it.cause?.trim()?.takeIf(String::isNotEmpty),
        ) }

/** The number of days of the restart list and its marks. */
const val RESTART_DAYS: Long = 7

private const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
