package dev.nightjar.mast.quality.static.replay

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import java.io.File

/**
 * The replay engine as the replay gate sees it.
 *
 * The real implementation is the replay engine with the virtual clock (a later task, not built yet).
 * It feeds the events of one fixture through the full pipeline (bus, analyzers, correlation) on a
 * virtual clock and returns what came out. The gate finds it with [java.util.ServiceLoader]: the
 * engine registers its class in `META-INF/services/dev.nightjar.mast.quality.static.replay.ReplayDriver`
 * on the test runtime classpath of this module. Until then the gate tests use a fake driver.
 *
 * Contract for an implementation:
 * - [run] is deterministic: the same fixture with the same analyzer versions gives the same
 *   findings and incidents in the same order, and the same [ReplayRun.determinismHash].
 * - [run] reads only the fixture file. It opens no socket and writes nothing outside the build folder.
 * - [run] throws when the fixture cannot be replayed. The gate counts that as a failure.
 */
interface ReplayDriver {
    /** The analyzers this driver runs, as analyzer id to analyzer version. */
    val analyzerVersions: Map<String, Int>

    /** Replays [fixture] once. */
    fun run(fixture: ReplayFixture): ReplayRun
}

/** The corpus sources of the manifest. GPL sources are never committed; the replay job downloads them. */
enum class CorpusSource(val key: String, val committed: Boolean) {
    REFERENCE_DEVICE("reference-device", true),
    LAB_SRSRAN("lab-srsran", true),
    LAB_OPEN5GS("lab-open5gs", true),
    DEVILRAY_STYLE("devilray-style", true),
    SNOOPSNITCH_PUBLIC("snoopsnitch-public", false),
    RAYHUNTER_PUBLIC("rayhunter-public", false),
    ;

    companion object {
        fun of(key: String): CorpusSource? = entries.firstOrNull { it.key == key }
    }
}

/**
 * One manifest entry, with its file found.
 *
 * @property expected the incident types the fixture must produce. Empty for a benign fixture.
 * @property days the length of a benign capture in days, or null for a labelled fixture.
 */
class ReplayFixture(
    val id: String,
    val file: File,
    val sha256: String,
    val source: CorpusSource,
    val expected: Set<IncidentType>,
    val benign: Boolean,
    val days: Double?,
    val fast: Boolean,
)

/** One finding that an analyzer raised during a replay. */
data class ReplayFinding(
    val analyzerId: String,
    val analyzerVersion: Int,
    val incidentType: IncidentType,
    val sim: Int,
)

/** One incident that correlation opened during a replay, with the verdict the user would see. */
data class ReplayIncident(
    val incidentType: IncidentType,
    val verdict: Verdict,
    val sim: Int,
    val tsEpochMs: Long,
)

/**
 * The output of one replay.
 *
 * @property simsCovered the SIM slots that had events in the fixture. The benign check counts the
 *   capture days for each of them.
 * @property determinismHash the engine's own hash of everything it produced (lower-case hex).
 */
class ReplayRun(
    val findings: List<ReplayFinding>,
    val incidents: List<ReplayIncident>,
    val simsCovered: Set<Int>,
    val determinismHash: String,
) {
    /**
     * The findings and incidents as bytes, in run order. Two runs with equal bytes produced the same
     * output. The gate compares these bytes itself and does not rely on the engine hash alone.
     */
    fun canonicalBytes(): ByteArray = buildString {
        for (f in findings) {
            append("F|").append(f.analyzerId).append('|').append(f.analyzerVersion).append('|')
                .append(f.incidentType.name).append('|').append(f.sim).append('\n')
        }
        for (i in incidents) {
            append("I|").append(i.incidentType.name).append('|').append(i.verdict.name).append('|')
                .append(i.sim).append('|').append(i.tsEpochMs).append('\n')
        }
        append("S|").append(simsCovered.sorted().joinToString(",")).append('\n')
    }.toByteArray(Charsets.UTF_8)
}
