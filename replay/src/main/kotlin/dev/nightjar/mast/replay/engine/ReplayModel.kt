package dev.nightjar.mast.replay.engine

import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.correlation.notify.NotificationIntent

/**
 * One analyzer that a replay runs, by its descriptor ID and, optionally, one version.
 *
 * @property version the descriptor version, or null for the installed version.
 */
data class AnalyzerPin(val id: String, val version: Int? = null) {
    init {
        require(ID.matches(id)) { "Not an analyzer ID: $id" }
        require(version == null || version >= 1) { "An analyzer version is 1 or more: $version" }
    }

    override fun toString(): String = if (version == null) id else "$id@$version"

    companion object {
        private val ID = Regex("[a-z][a-z0-9_]{0,63}")

        /** Parses `id` or `id@version`. Throws [IllegalArgumentException] for any other text. */
        fun parse(text: String): AnalyzerPin {
            val parts = text.trim().split('@')
            require(parts.size in 1..2) { "Write an analyzer as id or id@version: $text" }
            val version = parts.getOrNull(1)?.let { v ->
                require(v.length in 1..MAX_VERSION_DIGITS && v.all(Char::isDigit)) { "Not a version: $text" }
                v.toInt()
            }
            return AnalyzerPin(parts[0], version)
        }

        private const val MAX_VERSION_DIGITS = 6
    }
}

/**
 * What one replay runs.
 *
 * @property analyzers the analyzers to run. Empty runs every installed analyzer. Two pins with the
 *   same ID are refused, because one lane runs one version of an analyzer.
 * @property sims the SIM slots to replay. Empty replays every slot. Device-wide events always count.
 * @property simSlots the SIM slots that the context keeps a record for, from 0.
 * @property initialCallActivity the call state before the first call-state event, for a recording
 *   that started during a call. It holds until the first call of the recording ends. The default
 *   is idle.
 * @property tailNs how long the virtual clock runs on after the last event, so timers, idle groups
 *   and the 10, 15 and 30 minute correlator windows end.
 * @property maxEvents the most events read from the source. The rest are not read and counted.
 * @property maxFindings the most findings kept in the result. Every finding still counts and runs.
 * @property maxIntents the most notification intents kept in the result.
 */
data class ReplaySelection(
    val analyzers: List<AnalyzerPin> = emptyList(),
    val sims: Set<Int> = emptySet(),
    val simSlots: Int = DEFAULT_SIM_SLOTS,
    val initialCallActivity: CallActivity = CallActivity.IDLE,
    val tailNs: Long = DEFAULT_TAIL_NS,
    val maxEvents: Long = DEFAULT_MAX_EVENTS,
    val maxFindings: Int = DEFAULT_MAX_FINDINGS,
    val maxIntents: Int = DEFAULT_MAX_INTENTS,
) {
    init {
        require(analyzers.map { it.id }.toSet().size == analyzers.size) { "An analyzer is named more than once." }
        require(sims.all { it >= 0 }) { "A SIM slot is 0 or more." }
        require(simSlots in 1..MAX_SIM_SLOTS) { "The SIM slots are from 1 to $MAX_SIM_SLOTS: $simSlots" }
        require(tailNs in 0..MAX_TAIL_NS) { "The tail is from 0 to 24 hours: $tailNs" }
        require(maxEvents > 0) { "At least one event is read: $maxEvents" }
        require(maxFindings >= 0 && maxIntents >= 0) { "The result limits are 0 or more." }
    }

    companion object {
        const val DEFAULT_SIM_SLOTS: Int = 2
        const val MAX_SIM_SLOTS: Int = 7
        const val DEFAULT_TAIL_NS: Long = 60L * 60L * 1_000_000_000L
        const val MAX_TAIL_NS: Long = 24L * 60L * 60L * 1_000_000_000L
        const val DEFAULT_MAX_EVENTS: Long = 50_000_000L
        const val DEFAULT_MAX_FINDINGS: Int = 100_000
        const val DEFAULT_MAX_INTENTS: Int = 10_000
    }
}

/** One incident of a replay. */
data class ReplayIncident(val incident: Incident)

/** One analyzer that ran, with the number of findings it made. */
data class AnalyzerRun(val id: String, val version: Int, val source: String, val findings: Long)

/**
 * The counters of one replay. Each count says what happened to the input, so nothing is lost
 * without a trace.
 *
 * @property eventsRead the events read from the source.
 * @property eventsReplayed the events that went through the pipeline.
 * @property eventsUndecodable the source records that held no readable event.
 * @property eventsFiltered the events of a SIM slot that the selection left out.
 * @property eventsMalformed the events with a negative time or a SIM index below -1.
 * @property eventsLate the events up to one second older than the virtual clock. They ran at the
 *   current virtual time.
 * @property noLane the events of a SIM index when every detection lane was in use.
 * @property segments the times the event clock went back by more than one second (a new boot or a
 *   joined capture). Each one forgets every analyzer state, like a monitoring gap.
 * @property gaps the monitoring gaps in the input.
 * @property detectionTicks the timer ticks given to the detection lanes.
 * @property correlatorTicks the correlator ticks.
 * @property skippedTicks the detection ticks left out of a long silence. A timer due in the silence
 *   ends at the next tick.
 * @property healthEvents the pipeline-health events that the lanes made. A replay never publishes them.
 * @property findingsDropped the findings left out of the result after [ReplaySelection.maxFindings].
 * @property intentsDropped the intents left out of the result after [ReplaySelection.maxIntents].
 * @property correlatorFailures the correlator steps that failed.
 * @property firstNs the virtual time of the first event, or null with no event.
 * @property lastNs the virtual time when the replay ended, or null with no event.
 * @property eventsByType the replayed events by body type. An event with no known body type is not counted here.
 */
data class ReplayStats(
    val eventsRead: Long = 0,
    val eventsReplayed: Long = 0,
    val eventsUndecodable: Long = 0,
    val eventsFiltered: Long = 0,
    val eventsMalformed: Long = 0,
    /** True when the source had more than [ReplaySelection.maxEvents] events; the rest were not read. */
    val truncated: Boolean = false,
    val eventsLate: Long = 0,
    val noLane: Long = 0,
    val segments: Long = 0,
    val gaps: Long = 0,
    val detectionTicks: Long = 0,
    val correlatorTicks: Long = 0,
    val skippedTicks: Long = 0,
    val healthEvents: Long = 0,
    val findingsDropped: Long = 0,
    val intentsDropped: Long = 0,
    val correlatorFailures: Long = 0,
    val firstNs: Long? = null,
    val lastNs: Long? = null,
    val eventsByType: Map<EventType, Long> = emptyMap(),
)

/**
 * The result of one replay. The report task builds the report and the scores from it.
 *
 * @property incidents every incident, by start time, then ID.
 * @property findings the findings in the order that the lanes made them, at most
 *   [ReplaySelection.maxFindings].
 * @property analyzers the analyzers that ran, by ID.
 * @property intents the notification intents that the correlator made. A replay never delivers them.
 * @property problems what did not load or could not run, in plain words, for the report.
 */
data class ReplayResult(
    val incidents: List<ReplayIncident>,
    val findings: List<Finding>,
    val analyzers: List<AnalyzerRun>,
    val intents: List<NotificationIntent>,
    val stats: ReplayStats,
    val problems: List<String>,
)

/** A replay that cannot go on: an unreadable source or a pipeline that does not settle. */
class ReplayException(message: String, cause: Throwable? = null) : Exception(message, cause)
