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

    /** Monitoring works, but a source is degraded. */
    DEGRADED,

    /** NightJar cannot see the modem now. */
    NOT_WATCHING,

    /** Monitoring is starting. */
    STARTING,

    /** A health source is bound, but it gave no state (not yet, or an error). */
    UNKNOWN,

    /** No health source is bound in this build. */
    NOT_AVAILABLE,
}

/** What a part of the coverage chart shows. */
enum class CoverageKind {
    /** NightJar saw the modem. */
    SEEN,

    /** NightJar could not see the modem. */
    BLIND,

    /** The source does not say (for example, before monitoring started). Never shown as seen. */
    UNKNOWN,
}

/** Why NightJar was blind, when it is known. */
enum class BlindCause { BOOT_GAP, MODEM_RESTART, UNKNOWN }

/** One part of a coverage day, in epoch milliseconds. */
data class CoverageSpanUi(val startMs: Long, val endMs: Long, val kind: CoverageKind, val cause: BlindCause? = null)

/** One coverage day. A day with no spans is still to come. */
data class CoverageDayUi(val date: LocalDate, val spans: List<CoverageSpanUi>)

/**
 * The "When NightJar could see" card.
 *
 * @property seenPercent The seen share in percent, rounded down to two decimals, or null when no
 *   time was measured. It is below 100 when any blind time exists.
 * @property blindMs The total blind time inside the measured window.
 * @property measuredFromMs When measuring started, when that is inside the shown days (the percent
 *   is a share of the time since then); null when the measuring covers the whole range.
 */
data class CoverageUi(
    val days: List<CoverageDayUi>,
    val seenPercent: Double?,
    val blindMs: Long,
    val zone: ZoneId,
    val nowMs: Long,
    val measuredFromMs: Long? = null,
)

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
    val coverage: CoverageUi? = null,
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
    val bootGaps: List<TimeSpan> = emptyList(),
    val bootInstall: BootInstallUi = BootInstallUi(),
    val modemRefusals: List<String> = emptyList(),
    val modemLogsEncrypted: Boolean = false,
    val databaseKeyInSoftware: Boolean = false,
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
        MonitoringState.DEGRADED -> HealthHeadline.DEGRADED
        MonitoringState.BLIND -> HealthHeadline.NOT_WATCHING
        MonitoringState.STARTING -> HealthHeadline.STARTING
    }
}

/** The seen share in percent, rounded down to two decimals and kept below 100 while blind time exists. */
fun seenPercent(coverage: Coverage): Double? {
    val fraction = coverage.seenFraction ?: return null
    if (!fraction.isFinite()) return null
    val floored = floor(fraction.coerceIn(0.0, 1.0) * PERCENT_SCALE) / PERCENT_DIVISOR
    return if (coverage.blindMs > 0 && floored >= FULL_PERCENT) MAX_BLIND_PERCENT else floored
}

/**
 * Splits [coverage] into days for the chart. Time after [nowMs] is still to come (no span). Time
 * inside the measured window is seen, except the blind spans, which are blind; a blind span that
 * overlaps a modem restart has the restart cause. Time in the range before the window starts or
 * after it ends is unknown, never seen: nobody measured it. Boot gaps (power-on to the start of
 * monitoring) are blind too, with the boot gap cause, also when the feed does not list them and
 * also before the window. Overlapping blind spans and boot gaps are merged.
 */
/** Gaps under this length do not show: they merge into the day. */
const val MIN_SHOWN_GAP_MS: Long = 5L * 60_000L

fun coverageDays(
    coverage: Coverage,
    restarts: List<ModemRestart>,
    zone: ZoneId,
    nowMs: Long,
    bootGaps: List<TimeSpan> = emptyList(),
    minGapMs: Long = 0L,
): List<CoverageDayUi> {
    // A gap shorter than minGapMs (an app update, a quick restart) merges into the monitored time of its day.
    val blind = mergeSpans(coverage.blindSpans + bootGaps).filter { it.endMs - it.startMs >= minGapMs }
    val measuredFrom = coverage.measuredFromMs
    val measuredTo = coverage.measuredToMs
    val days = mutableListOf<CoverageDayUi>()
    var date = coverage.from
    while (!date.isAfter(coverage.to)) {
        val dayStart = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val pastEnd = minOf(date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), nowMs)
        val spans = mutableListOf<CoverageSpanUi>()
        if (pastEnd > dayStart) {
            val cuts = sortedSetOf(dayStart, pastEnd)
            for (edge in listOf(measuredFrom, measuredTo)) if (edge in dayStart..pastEnd) cuts += edge
            val blindToday = blind.mapNotNull { span ->
                val start = maxOf(span.startMs, dayStart)
                val end = minOf(span.endMs, pastEnd)
                if (end > start) TimeSpan(start, end) else null
            }
            for (span in blindToday) {
                cuts += span.startMs
                cuts += span.endMs
            }
            val points = cuts.toList()
            for (index in 0 until points.size - 1) {
                val start = points[index]
                val end = points[index + 1]
                val blindSpan = blindToday.firstOrNull { it.startMs <= start && it.endMs >= end }
                val piece = when {
                    blindSpan != null -> CoverageSpanUi(start, end, CoverageKind.BLIND, causeOf(blindSpan, restarts, bootGaps))
                    start >= measuredFrom && end <= measuredTo -> CoverageSpanUi(start, end, CoverageKind.SEEN)
                    else -> CoverageSpanUi(start, end, CoverageKind.UNKNOWN)
                }
                val last = spans.lastOrNull()
                if (last != null && last.kind == piece.kind && last.cause == piece.cause && last.endMs == piece.startMs) {
                    spans[spans.lastIndex] = last.copy(endMs = piece.endMs)
                } else {
                    spans += piece
                }
            }
        }
        days += CoverageDayUi(date, spans)
        date = date.plusDays(1)
    }
    return days
}

/**
 * The cause of one blind piece of a day. Only the piece of the day that holds the restart has the
 * restart cause: a long blind span that holds one restart is not a restart on every day it covers.
 */
private fun causeOf(span: TimeSpan, restarts: List<ModemRestart>, bootGaps: List<TimeSpan>): BlindCause = when {
    bootGaps.any { it.startMs < span.endMs && it.endMs > span.startMs } -> BlindCause.BOOT_GAP
    restarts.any { it.atMs < span.endMs && it.atMs + it.durationMs.coerceAtLeast(0L) >= span.startMs } ->
        BlindCause.MODEM_RESTART
    else -> BlindCause.UNKNOWN
}

/** Sorts [spans] and joins the ones that overlap or touch. */
private fun mergeSpans(spans: List<TimeSpan>): List<TimeSpan> {
    val merged = ArrayList<TimeSpan>()
    for (span in spans.sortedBy { it.startMs }) {
        val last = merged.lastOrNull()
        if (last != null && span.startMs <= last.endMs) {
            merged[merged.lastIndex] = TimeSpan(last.startMs, maxOf(last.endMs, span.endMs))
        } else {
            merged += span
        }
    }
    return merged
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

/**
 * The start of the measured window of [coverage] when it is after the first moment of the range
 * (the app measured only part of the range), or null when the window starts with the range.
 */
fun measuredFromInside(coverage: Coverage, zone: ZoneId): Long? {
    val rangeStart = coverage.from.atStartOfDay(zone).toInstant().toEpochMilli()
    return coverage.measuredFromMs.takeIf { it > rangeStart }
}

/** The first day of the 7-day coverage range that ends on [today]. */
fun weekStart(today: LocalDate): LocalDate = today.minusDays(COVERAGE_DAYS - 1)

/** The number of days in the coverage chart. */
const val COVERAGE_DAYS: Long = 7

private const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
private const val PERCENT_SCALE = 10_000.0
private const val PERCENT_DIVISOR = 100.0
private const val FULL_PERCENT = 100.0
private const val MAX_BLIND_PERCENT = 99.99
