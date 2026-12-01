package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate

/**
 * The health of monitoring and the coverage history, for the health screen.
 *
 * @since apiLevel 1
 */
public interface HealthFeed {
    /**
     * Emits the current health, then a new value each time it changes. The first value comes
     * without delay.
     *
     * @since apiLevel 1
     */
    public fun health(): Flow<HealthStatus>

    /**
     * Emits when the app could and could not see the modem from [from] to [to], both included,
     * in the device time zone.
     *
     * @throws IllegalArgumentException when the range is not valid (see [ReadLimits.days]).
     * @since apiLevel 1
     */
    public fun coverage(from: LocalDate, to: LocalDate): Flow<Coverage>
}

/**
 * The state of one data source.
 *
 * @since apiLevel 1
 */
public enum class SourceState {
    /** The source sends data. */
    LIVE,

    /** The source sends part of its data, or sends it late. */
    DEGRADED,

    /** The source can work on this device but sends no data now. */
    OFF,

    /** The source cannot work on this device. */
    NOT_AVAILABLE,

    /** The app does not know the state yet. */
    UNKNOWN,
}

/**
 * The state of one named data source.
 *
 * @property sourceId The stable ID of the source.
 * @property state The state.
 * @property lastDataMs When the source last sent data, in UTC epoch milliseconds, or null.
 * @since apiLevel 1
 */
public data class SourceHealth(
    public val sourceId: String,
    public val state: SourceState,
    public val lastDataMs: Long? = null,
) {
    init {
        require(sourceId.isNotBlank()) { "A source needs an ID." }
        require(lastDataMs == null || lastDataMs >= 0) { "A time cannot be negative: $lastDataMs" }
    }
}

/**
 * One modem restart.
 *
 * @property atMs When the modem restarted, in UTC epoch milliseconds.
 * @property durationMs How long the modem was not available, in milliseconds.
 * @property placeName The saved place where the restart happened, or null.
 * @property cause Short text that says why the modem restarted, from the restart record, or null when
 *   the record has none.
 * @since apiLevel 1
 */
public data class ModemRestart(
    public val atMs: Long,
    public val durationMs: Long,
    public val placeName: String? = null,
    public val cause: String? = null,
) {
    init {
        require(atMs >= 0) { "A time cannot be negative: $atMs" }
        require(durationMs >= 0) { "A duration cannot be negative: $durationMs" }
    }
}

/**
 * SIM settings that the carrier can change remotely. For each value, null means that the app
 * cannot see it.
 *
 * @property sim The SIM. It cannot be [SimSlot.DEVICE].
 * @property callForwarding True when call forwarding is on.
 * @property simAppsChanged True when the SIM apps changed.
 * @property voicemailChanged True when the voicemail number changed.
 * @since apiLevel 1
 */
public data class SimServices(
    public val sim: SimSlot,
    public val callForwarding: Boolean? = null,
    public val simAppsChanged: Boolean? = null,
    public val voicemailChanged: Boolean? = null,
) {
    init {
        require(!sim.isDevice) { "SIM services belong to one SIM." }
    }
}

/**
 * The parts of monitoring that can have a problem.
 *
 * @since apiLevel 1
 */
public enum class MonitoringPart {
    /** Root access. */
    ROOT,

    /** The root bridge process. */
    BRIDGE,

    /** The link from the bridge to the modem. */
    MODEM_LINK,

    /** The stream of modem logs. */
    MODEM_LOGS,

    /** The correlator that joins events into incidents. */
    CORRELATOR,

    /** The store of events. */
    STORE,

    /** The boot module. */
    BOOT_MODULE,

    /** The LSPosed hook. */
    HOOK,

    /** The checks: the detector scheduler and the analyzers that give verdicts. */
    CHECKS,

    /** Protection: the place trigger and the reconciler that apply the user's rules. */
    PROTECTION,

    /** The monitoring foreground service that keeps the app running. */
    SERVICE,
}

/**
 * What is wrong with a part. The app sets a cause only on proof of a fault in something that
 * should run.
 *
 * @since apiLevel 1
 */
public enum class ProblemCause {
    /** The user did not grant access. */
    NOT_GRANTED,

    /** The part stopped. */
    STOPPED,

    /** The part could not start. */
    FAILED_TO_START,

    /** The link is down. */
    LINK_DOWN,

    /** The part ran but sent no data for a long time. */
    NO_DATA,

    /** The part still runs but part of its work fails. */
    PARTLY_FAILING,
}

/**
 * The one action that the screen offers for a problem.
 *
 * @since apiLevel 1
 */
public enum class ProblemAction {
    /** Grant root access. */
    GRANT_ROOT,

    /** Restart monitoring. */
    RESTART_MONITORING,

    /** Restart the modem. */
    RESTART_MODEM,

    /** Open the guide that installs the boot module. */
    INSTALL_BOOT_MODULE,

    /** Open the guide that installs the hook. */
    INSTALL_HOOK,

    /** No action is possible. The screen shows the cause only. */
    NONE,
}

/**
 * One proved problem of monitoring.
 *
 * @property part The part with the problem.
 * @property cause What is wrong.
 * @property sinceMs When the problem began, in UTC epoch milliseconds.
 * @property action The one action to offer.
 * @since apiLevel 1
 */
public data class MonitoringProblem(
    public val part: MonitoringPart,
    public val cause: ProblemCause,
    public val sinceMs: Long,
    public val action: ProblemAction = ProblemAction.NONE,
) {
    init {
        require(sinceMs >= 0) { "A time cannot be negative: $sinceMs" }
    }
}

/**
 * The health of monitoring.
 *
 * @property monitoring How well the app can see the modem now.
 * @property bridge The state of the root bridge.
 * @property modemData The state of the modem data stream.
 * @property sources The state of each data source, each source at most once.
 * @property restarts The modem restarts in the last 7 days, in time order.
 * @property batteryPercentPerDay The battery that monitoring uses, in percent per day, or null
 *   when not measured yet.
 * @property simServices The remote-change state of each SIM, each SIM at most once.
 * @property updatedMs When the health last changed, in UTC epoch milliseconds.
 * @property problems The problems that the app proved, each part at most once. Empty when nothing is
 *   wrong. A part that is unknown, not visible on this phone or not available is not a problem.
 * @property monitoringSinceMs When monitoring started, in UTC epoch milliseconds, or null when it has
 *   not started. The screen shows it as "since power-on at 06:41".
 * @since apiLevel 1
 */
public data class HealthStatus(
    public val monitoring: MonitoringState,
    public val bridge: SourceState,
    public val modemData: SourceState,
    public val sources: List<SourceHealth> = emptyList(),
    public val restarts: List<ModemRestart> = emptyList(),
    public val batteryPercentPerDay: Double? = null,
    public val simServices: List<SimServices> = emptyList(),
    public val updatedMs: Long,
    public val problems: List<MonitoringProblem> = emptyList(),
    public val monitoringSinceMs: Long? = null,
) {
    init {
        require(sources.map { it.sourceId }.toSet().size == sources.size) { "Each source appears once." }
        require(problems.map { it.part }.toSet().size == problems.size) { "Each part has at most one problem." }
        require(monitoringSinceMs == null || monitoringSinceMs >= 0) { "A time cannot be negative: $monitoringSinceMs" }
        restarts.zipWithNext().forEach { (a, b) ->
            require(b.atMs >= a.atMs) { "Restarts must be in time order." }
        }
        require(batteryPercentPerDay == null || (batteryPercentPerDay.isFinite() && batteryPercentPerDay >= 0.0)) {
            "A battery use must be a finite number of 0 or more: $batteryPercentPerDay"
        }
        require(simServices.map { it.sim }.toSet().size == simServices.size) { "Each SIM appears once." }
        require(updatedMs >= 0) { "An update time cannot be negative: $updatedMs" }
    }
}

/**
 * When the app could and could not see the modem in a day range.
 *
 * The app measures only from [measuredFromMs] to [measuredToMs]. Time in the range before
 * [measuredFromMs] (for example, before the app was installed) and after [measuredToMs] is unknown:
 * it is neither seen nor blind. Inside the measured window, all time that is not in [blindSpans] is
 * seen. Time in the future is neither seen nor blind.
 *
 * @property from The first day.
 * @property to The last day.
 * @property seenMs The time when the app could see the modem, in milliseconds.
 * @property blindSpans The spans when the app could not see the modem, in time order, with no
 *   overlap (the producer merges overlapping gaps, for example a SIM gap and a device-wide gap).
 *   Each span is inside the measured window.
 * @property measuredFromMs The start of the measured window, in epoch milliseconds.
 * @property measuredToMs The end of the measured window, in epoch milliseconds. It is not before
 *   [measuredFromMs]. An empty window (both equal) means that nothing was measured.
 * @since apiLevel 1
 */
public data class Coverage(
    public val from: LocalDate,
    public val to: LocalDate,
    public val seenMs: Long,
    public val blindSpans: List<TimeSpan>,
    public val measuredFromMs: Long,
    public val measuredToMs: Long,
) {
    init {
        ReadLimits.days(from, to)
        require(seenMs >= 0) { "A duration cannot be negative: $seenMs" }
        require(measuredFromMs >= 0) { "A time cannot be negative: $measuredFromMs" }
        require(measuredToMs >= measuredFromMs) { "The measured window cannot end before it starts." }
        requireOrdered(blindSpans, "Blind spans")
        blindSpans.forEach {
            require(it.startMs >= measuredFromMs && it.endMs <= measuredToMs) {
                "A blind span must be inside the measured window."
            }
        }
    }

    /**
     * The blind time, in milliseconds.
     *
     * @since apiLevel 1
     */
    public val blindMs: Long
        get() = blindSpans.sumOf { it.durationMs }

    /**
     * The seen share of the past time in the range, from 0.0 to 1.0. Null when no time has passed.
     *
     * @since apiLevel 1
     */
    public val seenFraction: Double?
        get() {
            val total = seenMs.toDouble() + blindMs.toDouble()
            return if (total == 0.0) null else seenMs.toDouble() / total
        }
}
