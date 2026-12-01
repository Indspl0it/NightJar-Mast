package dev.nightjar.mast.replay.report

import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.replay.engine.ReplayIncident
import dev.nightjar.mast.replay.engine.ReplayResult

/**
 * The time range of one incident.
 *
 * @property startMs the wall-clock start, in milliseconds since the Unix epoch.
 * @property endMs the wall-clock end.
 * @property startNs the start on the event clock of the replay.
 * @property endNs the end on the event clock.
 */
data class ReportRange(val startMs: Long, val endMs: Long, val startNs: Long, val endNs: Long)

/**
 * One incident of a report.
 *
 * @property sims the SIM slots of the incident, sorted. -1 is the device.
 * @property cluster the cluster key of the incident's first signal, or an empty text without one.
 * @property type the incident type key.
 * @property verdict the verdict key ([ReportKeys.verdict]).
 * @property gates the gate IDs that changed the verdict, sorted.
 * @property signals the signals as `analyzer:signal`, distinct and sorted.
 * @property count the fold count.
 * @property range the time range.
 */
data class ReportIncident(
    val sims: List<Int>,
    val cluster: String,
    val type: String,
    val verdict: String,
    val gates: List<String>,
    val signals: List<String>,
    val count: Int,
    val range: ReportRange,
)

/** The findings of one analyzer version. */
data class ReportAnalyzer(val id: String, val version: Int, val source: String, val findings: Long)

/**
 * The report of one replay. The same model comes from the phone and from the PC, so two reports
 * can be compared ([ReportDiff]) and scored ([ExpectedScoring]).
 *
 * @property incidents every incident, by start time, then SIM, type and cluster.
 * @property analyzers the analyzer versions that ran, by ID.
 * @property eventsReplayed the events that went through the pipeline.
 * @property firstNs the event time of the first event, or null without events.
 * @property lastNs the event time at the end of the replay, or null without events.
 * @property problems what did not load or could not run, in plain words.
 * @property score the score against an expected file, or null without one.
 */
data class ReplayReport(
    val incidents: List<ReportIncident>,
    val analyzers: List<ReportAnalyzer>,
    val eventsReplayed: Long,
    val firstNs: Long?,
    val lastNs: Long?,
    val problems: List<String>,
    val score: ReportScore? = null,
) {
    /** The replayed time in days, or null when it is not known or zero. */
    val days: Double?
        get() {
            val first = firstNs ?: return null
            val last = lastNs ?: return null
            if (last <= first) return null
            return (last - first).toDouble() / NS_PER_DAY
        }

    companion object {
        /** Nanoseconds per day. */
        const val NS_PER_DAY: Double = 86_400.0 * 1_000_000_000.0

        /** Builds the report of [result]. */
        fun of(result: ReplayResult): ReplayReport = ReplayReport(
            incidents = result.incidents.map { incidentOf(it) }.sortedWith(INCIDENT_ORDER),
            analyzers = result.analyzers
                .map { ReportAnalyzer(it.id, it.version, it.source, it.findings) }
                .sortedWith(compareBy({ it.id }, { it.version })),
            eventsReplayed = result.stats.eventsReplayed,
            firstNs = result.stats.firstNs,
            lastNs = result.stats.lastNs,
            problems = result.problems,
        )

        /** The order of the incidents of a report. */
        val INCIDENT_ORDER: Comparator<ReportIncident> = compareBy<ReportIncident>(
            { it.range.startNs },
            { it.sims.joinToString(",") },
            { it.type },
            { it.cluster },
        )

        private fun incidentOf(item: ReplayIncident): ReportIncident {
            val incident = item.incident
            return ReportIncident(
                sims = incident.sims.map { it.index }.sorted(),
                cluster = incident.signals.firstOrNull()?.clusterKey.orEmpty(),
                type = incident.type.key,
                verdict = ReportKeys.verdict(incident.verdict),
                gates = incident.gatesApplied.map { it.id }.sorted(),
                signals = incident.signals.map { "${it.analyzerId}:${it.signalKey}" }.distinct().sorted(),
                count = incident.foldCount,
                range = ReportRange(incident.startEpochMs, incident.endEpochMs, incident.startNs, incident.endNs),
            )
        }
    }
}

/** The text keys of the report and the expected files. */
object ReportKeys {
    const val LIKELY_ATTACK: String = "likely_attack"
    const val WORTH_A_LOOK: String = "worth_a_look"
    const val INFO: String = "info"

    /** The key of [verdict]. */
    fun verdict(verdict: Verdict): String = when (verdict) {
        Verdict.LIKELY_ATTACK -> LIKELY_ATTACK
        Verdict.WORTH_A_LOOK -> WORTH_A_LOOK
        Verdict.INFO -> INFO
    }

    /** The verdict of [key], or null when [key] is not a verdict key. */
    fun verdictOf(key: String): Verdict? = when (key) {
        LIKELY_ATTACK -> Verdict.LIKELY_ATTACK
        WORTH_A_LOOK -> Verdict.WORTH_A_LOOK
        INFO -> Verdict.INFO
        else -> null
    }
}
