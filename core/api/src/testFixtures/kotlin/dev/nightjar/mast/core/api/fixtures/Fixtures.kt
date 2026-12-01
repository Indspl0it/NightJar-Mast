package dev.nightjar.mast.core.api.fixtures

import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.Verdict
import nightjar.contract.v1.NormalizedEvent

/**
 * The file name suffixes of the fixture forms.
 *
 * - Analyzer fixture: `<name>.events.jsonl` and `<name>.expected.yaml`.
 * - Pipeline replay fixture: the analyzer fixture files plus `<name>.incidents.yaml`.
 * - Backend fixture: `<name>.frames.bin` and `<name>.events.jsonl`.
 */
public object FixtureFiles {
    public const val EVENTS: String = ".events.jsonl"
    public const val EXPECTED: String = ".expected.yaml"
    public const val INCIDENTS: String = ".incidents.yaml"
    public const val FRAMES: String = ".frames.bin"

    /** The largest text fixture file. */
    public const val MAX_TEXT_BYTES: Int = 64 * 1024 * 1024

    /** The largest line of an events file. */
    public const val MAX_LINE_CHARS: Int = 1024 * 1024

    /** The largest frames file. */
    public const val MAX_FRAMES_BYTES: Int = 64 * 1024 * 1024

    /** The largest single frame of a frames file. */
    public const val MAX_FRAME_BYTES: Int = 1024 * 1024
}

/**
 * The content of an events file.
 *
 * @property context The initial context values from the optional first line
 *   `{"context": {...}}`, by context field name, or null when the file has no context line. The
 *   replay harness applies them to the initial SIM context before the first event.
 * @property events The normalized events, in file order.
 */
public data class EventsFile(
    public val context: Map<String, FixtureValue>?,
    public val events: List<NormalizedEvent>,
)

/**
 * One finding that an analyzer must make.
 *
 * @property analyzer The analyzer ID.
 * @property version The analyzer version.
 * @property reason The finding reason.
 * @property severity The raw severity of the finding.
 * @property evidenceSeqs The sequence numbers of the evidence events, in order.
 */
public data class ExpectedFinding(
    public val analyzer: String,
    public val version: Int,
    public val reason: String,
    public val severity: RawSeverity,
    public val evidenceSeqs: List<Long>,
)

/**
 * One incident that a pipeline replay must make.
 *
 * @property type The incident type.
 * @property verdict The verdict.
 * @property foldCount How many findings the incident folded.
 * @property gates The gates that applied, in order.
 */
public data class ExpectedIncident(
    public val type: IncidentType,
    public val verdict: Verdict,
    public val foldCount: Int,
    public val gates: List<GateId>,
)

/**
 * An analyzer fixture. Negative fixtures have no expected findings.
 *
 * @property name The fixture name, the common part of the file names.
 * @property events The events file.
 * @property expected The findings that the analyzer must make. Empty for a negative fixture.
 */
public data class AnalyzerFixture(
    public val name: String,
    public val events: EventsFile,
    public val expected: List<ExpectedFinding>,
)

/**
 * A pipeline replay fixture: an analyzer fixture plus the expected incidents.
 *
 * @property analyzer The events and the expected findings.
 * @property incidents The incidents that the replay must make.
 */
public data class PipelineFixture(
    public val analyzer: AnalyzerFixture,
    public val incidents: List<ExpectedIncident>,
)

/**
 * A backend fixture: recorded vendor frames and the normalized events that the backend must make
 * from them.
 *
 * @property name The fixture name.
 * @property frames The raw vendor frames, in order.
 * @property events The expected events.
 */
public class BackendFixture(
    public val name: String,
    frames: List<ByteArray>,
    public val events: EventsFile,
) {
    /** The raw vendor frames, as copies. */
    public val frames: List<ByteArray> = frames.map { it.copyOf() }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BackendFixture) return false
        return name == other.name && events == other.events && frames.size == other.frames.size &&
            frames.indices.all { frames[it].contentEquals(other.frames[it]) }
    }

    override fun hashCode(): Int =
        31 * (31 * name.hashCode() + events.hashCode()) + frames.fold(1) { acc, f -> 31 * acc + f.contentHashCode() }

    override fun toString(): String = "BackendFixture(name=$name, frames=${frames.size}, events=${events.events.size})"
}
