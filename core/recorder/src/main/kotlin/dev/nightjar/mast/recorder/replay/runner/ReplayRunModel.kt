package dev.nightjar.mast.recorder.replay.runner

import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import okio.ByteString

/**
 * One analyzer that a replay runs, by its descriptor ID and, optionally, one archived version.
 *
 * @property version the descriptor version, or null for the installed version.
 */
data class ReplayAnalyzer(val id: String, val version: Int? = null) {
    init {
        require(ID.matches(id)) { "Not an analyzer ID: $id" }
        require(version == null || version >= 1) { "An analyzer version is 1 or more: $version" }
    }

    companion object {
        private val ID = Regex("[a-z][a-z0-9_]{0,63}")
    }
}

/**
 * What the user asks a replay to do.
 *
 * @property range the recorded time range and the SIM selection.
 * @property analyzers the analyzers to run. Empty runs every installed analyzer. One analyzer ID
 *   comes at most once, because one replay runs one version of an analyzer.
 */
data class ReplayRequest(val range: ReplayRange, val analyzers: List<ReplayAnalyzer> = emptyList()) {
    init {
        require(analyzers.map { it.id }.toSet().size == analyzers.size) { "An analyzer is named more than once." }
        require(analyzers.size <= MAX_ANALYZERS) { "A replay runs at most $MAX_ANALYZERS named analyzers." }
        require(range.sims.size <= MAX_SIMS) { "A replay selects at most $MAX_SIMS SIM slots." }
    }

    companion object {
        /** The most analyzers one request names. */
        const val MAX_ANALYZERS: Int = 256

        /** The most SIM slots one request selects. */
        const val MAX_SIMS: Int = 8
    }
}

/** The state of one replay run. [key] is the value of the `replay_runs.state` column. */
enum class ReplayRunState(val key: String) {
    QUEUED("queued"),
    RUNNING("running"),
    COMPLETE("complete"),
    FAILED("failed"),
    CANCELLED("cancelled"),
    ;

    /** True when the run never runs again. */
    val finished: Boolean get() = this == COMPLETE || this == FAILED || this == CANCELLED

    companion object {
        /** The state with this [key], or null for an unknown key. */
        fun fromKey(key: String): ReplayRunState? = entries.firstOrNull { it.key == key }
    }
}

/**
 * One replay run, as the `replay_runs` table keeps it. The source of a recorder replay is always
 * `recorder`; the app writes that value.
 *
 * @property id the row ID, 0 before the insert.
 * @property createdMs the wall-clock time of the request.
 * @property sourceRef the time range and SIM selection, in plain text, for display.
 * @property analyzers the requested analyzers as a JSON list of {id, version, origin}.
 * @property checkpoint the saved progress ([ReplayCheckpoint]), so a run continues after process death.
 * @property summary the JSON summary of the finished segments, or null before the first segment ends.
 * @property finishedMs the time when the run ended, or null while it is not finished.
 */
data class ReplayRunRecord(
    val id: Long = 0,
    val createdMs: Long,
    val sourceRef: String,
    val analyzers: String,
    val state: ReplayRunState,
    val checkpoint: ByteString?,
    val summary: String? = null,
    val finishedMs: Long? = null,
)

/** The result of a conditional write to the run store. */
sealed interface ReplayWrite {
    /** The row matched the expected state and now holds the new values. */
    data object Done : ReplayWrite

    /** No row with that ID exists (for example, the user deleted the run). Nothing was written. */
    data object Missing : ReplayWrite

    /** The row was in [state], which the write did not expect. Nothing was written. */
    data class Conflict(val state: ReplayRunState) : ReplayWrite
}

/**
 * One analyzer that ran in a segment.
 *
 * @property origin where its descriptor came from, for example `installed` or `archive`.
 * @property findings the findings it made in the segment.
 */
data class ReplayAnalyzerRun(val id: String, val version: Int, val origin: String, val findings: Long) {
    init {
        require(id.isNotBlank()) { "An analyzer run needs an ID." }
        require(findings >= 0) { "A finding count is 0 or more: $findings" }
    }
}

/**
 * What the isolated pipeline made from one segment of the recording.
 *
 * @property findings the findings, in the order the pipeline made them.
 * @property incidents the incidents with their verdicts. They are never written to the incidents table.
 * @property findingsDropped the findings the pipeline left out of [findings] because of its limit.
 * @property problems what did not load or could not run, in plain words.
 * @property eventsByType the replayed events by body type, so a caller can say how many events of the
 *   types an analyzer needs the segment held.
 */
data class ReplaySegmentResult(
    val findings: List<Finding>,
    val incidents: List<Incident>,
    val analyzers: List<ReplayAnalyzerRun>,
    val eventsRead: Long,
    val eventsReplayed: Long,
    val eventsUndecodable: Long,
    val findingsDropped: Long = 0,
    val problems: List<String> = emptyList(),
    val eventsByType: Map<EventType, Long> = emptyMap(),
) {
    init {
        require(eventsRead >= 0 && eventsReplayed >= 0 && eventsUndecodable >= 0 && findingsDropped >= 0) {
            "Counts are 0 or more."
        }
    }
}

/**
 * The progress of a run.
 *
 * @property segmentsDone the segments that are finished and saved.
 * @property segmentsTotal all segments of the run, 1 or more.
 * @property eventsReplayed the events that went through the pipeline in the finished segments.
 * @property positionMs the wall-clock time up to which the recording is replayed.
 */
data class ReplayProgress(
    val runId: Long,
    val segmentsDone: Int,
    val segmentsTotal: Int,
    val eventsReplayed: Long,
    val positionMs: Long,
) {
    /** The finished part, from 0 to 100. */
    val percent: Int
        // Limit the Long before it becomes an Int: more done segments than total would overflow.
        get() = if (segmentsTotal <= 0) 0 else ((segmentsDone.toLong() * 100L) / segmentsTotal).coerceIn(0L, 100L).toInt()
}

/** What one call of [ReplayRunner.run] ended with. */
enum class ReplayOutcome {
    /** Every segment is finished and saved. */
    COMPLETE,

    /** The user cancelled the run. The saved segments stay. */
    CANCELLED,

    /** A segment failed. The run keeps its saved progress and can run again. */
    RETRY,

    /** The run failed for good. The row says why. */
    FAILED,

    /** The run does not exist (any more). */
    MISSING,
}

/** What [ReplayRunner.cancel] did. */
enum class ReplayCancel {
    /** The run was queued or running and is now cancelled. */
    CANCELLED,

    /** The run had ended already. Nothing changed. */
    ALREADY_FINISHED,

    /** No such run. */
    MISSING,
}
