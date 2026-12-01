package dev.nightjar.mast.recorder.replay.runner

import dev.nightjar.mast.core.api.model.detection.Verdict

/** One analyzer version in a summary: its origin and its findings over every finished segment. */
data class AnalyzerTotal(val origin: String, val findings: Long)

/** The key of one signal count: the signal key, the SIM slot index and the incident verdict. */
data class SignalVerdictKey(val signalKey: String, val sim: Int, val verdict: Verdict)

/**
 * The running totals of a replay over its finished segments. It is immutable: [plus] returns the
 * totals with one more segment. The checkpoint saves it, so a resumed run continues the same totals.
 *
 * Signal counts: each incident counts once for every distinct (signal key, SIM) pair of its findings
 * under the incident's verdict. The false-alarm check reads these counts.
 *
 * Every map and list is bounded. What does not fit is counted in a `...Dropped` value.
 */
data class ReplaySummary(
    val segmentsDone: Int = 0,
    val eventsRead: Long = 0,
    val eventsReplayed: Long = 0,
    val eventsUndecodable: Long = 0,
    val findings: Long = 0,
    val findingsDropped: Long = 0,
    val incidents: Long = 0,
    val analyzers: Map<Pair<String, Int>, AnalyzerTotal> = emptyMap(),
    val analyzersDropped: Long = 0,
    val signals: Map<SignalVerdictKey, Long> = emptyMap(),
    val signalsDropped: Long = 0,
    val problems: List<String> = emptyList(),
    val problemsDropped: Long = 0,
) {
    /** The totals with [segment] added. */
    fun plus(segment: ReplaySegmentResult): ReplaySummary {
        val analyzerMap = LinkedHashMap(analyzers)
        var analyzerDrops = analyzersDropped
        for (run in segment.analyzers) {
            val key = clip(run.id) to run.version
            val old = analyzerMap[key]
            when {
                old != null -> analyzerMap[key] = AnalyzerTotal(old.origin, sat(old.findings, run.findings))
                analyzerMap.size < MAX_ANALYZERS -> analyzerMap[key] = AnalyzerTotal(clip(run.origin), run.findings)
                else -> analyzerDrops = sat(analyzerDrops, 1)
            }
        }
        val signalMap = LinkedHashMap(signals)
        var signalDrops = signalsDropped
        for (incident in segment.incidents) {
            val pairs = incident.signals.asSequence()
                .map { clip(it.signalKey) to it.sim.index }
                .distinct()
            for ((signal, sim) in pairs) {
                val key = SignalVerdictKey(signal, sim, incident.verdict)
                val old = signalMap[key]
                when {
                    old != null -> signalMap[key] = sat(old, 1)
                    signalMap.size < MAX_SIGNALS -> signalMap[key] = 1
                    else -> signalDrops = sat(signalDrops, 1)
                }
            }
        }
        val problemList = ArrayList(problems)
        var problemDrops = problemsDropped
        for (problem in segment.problems) {
            val text = clip(problem)
            if (text in problemList) continue
            if (problemList.size < MAX_PROBLEMS) problemList += text else problemDrops = sat(problemDrops, 1)
        }
        return ReplaySummary(
            segmentsDone = if (segmentsDone == Int.MAX_VALUE) segmentsDone else segmentsDone + 1,
            eventsRead = sat(eventsRead, segment.eventsRead),
            eventsReplayed = sat(eventsReplayed, segment.eventsReplayed),
            eventsUndecodable = sat(eventsUndecodable, segment.eventsUndecodable),
            findings = sat(findings, segment.findings.size.toLong()),
            findingsDropped = sat(findingsDropped, segment.findingsDropped),
            incidents = sat(incidents, segment.incidents.size.toLong()),
            analyzers = analyzerMap,
            analyzersDropped = analyzerDrops,
            signals = signalMap,
            signalsDropped = signalDrops,
            problems = problemList,
            problemsDropped = problemDrops,
        )
    }

    /** The summary as the JSON object of the `replay_runs.summary` column. */
    fun toJson(segmentsTotal: Int, error: String? = null): String = buildString {
        append('{')
        append("\"segments_done\":").append(segmentsDone)
        append(",\"segments_total\":").append(segmentsTotal)
        append(",\"events_read\":").append(eventsRead)
        append(",\"events_replayed\":").append(eventsReplayed)
        append(",\"events_undecodable\":").append(eventsUndecodable)
        append(",\"findings\":").append(findings)
        append(",\"findings_dropped\":").append(findingsDropped)
        append(",\"incidents\":").append(incidents)
        append(",\"analyzers\":[")
        analyzers.entries.sortedWith(compareBy({ it.key.first }, { it.key.second })).forEachIndexed { i, (key, total) ->
            if (i > 0) append(',')
            append("{\"id\":").append(jsonString(key.first))
            append(",\"version\":").append(key.second)
            append(",\"origin\":").append(jsonString(total.origin))
            append(",\"findings\":").append(total.findings).append('}')
        }
        append("],\"analyzers_dropped\":").append(analyzersDropped)
        append(",\"signals\":[")
        signals.entries
            .sortedWith(compareBy({ it.key.signalKey }, { it.key.sim }, { -it.key.verdict.code }))
            .forEachIndexed { i, (key, count) ->
                if (i > 0) append(',')
                append("{\"signal\":").append(jsonString(key.signalKey))
                append(",\"sim\":").append(key.sim)
                append(",\"verdict\":").append(jsonString(verdictKey(key.verdict)))
                append(",\"incidents\":").append(count).append('}')
            }
        append("],\"signals_dropped\":").append(signalsDropped)
        append(",\"problems\":[")
        problems.forEachIndexed { i, text ->
            if (i > 0) append(',')
            append(jsonString(text))
        }
        append("],\"problems_dropped\":").append(problemsDropped)
        if (error != null) append(",\"error\":").append(jsonString(clip(error)))
        append('}')
    }

    companion object {
        /** The most analyzer versions a summary keeps. */
        const val MAX_ANALYZERS: Int = 512

        /** The most (signal, SIM, verdict) counts a summary keeps. */
        const val MAX_SIGNALS: Int = 4096

        /** The most distinct problem texts a summary keeps. */
        const val MAX_PROBLEMS: Int = 10

        /** The longest text a summary keeps, in characters. Longer text is cut. */
        const val MAX_TEXT_CHARS: Int = 512

        /** The stored key of a verdict: `info`, `worth_a_look` or `likely_attack`. */
        fun verdictKey(verdict: Verdict): String = when (verdict) {
            Verdict.INFO -> "info"
            Verdict.WORTH_A_LOOK -> "worth_a_look"
            Verdict.LIKELY_ATTACK -> "likely_attack"
        }

        /** The requested analyzers as the JSON list of the `replay_runs.analyzers` column. */
        fun analyzersJson(analyzers: List<ReplayAnalyzer>): String = buildString {
            append('[')
            analyzers.forEachIndexed { i, analyzer ->
                if (i > 0) append(',')
                append("{\"id\":").append(jsonString(analyzer.id))
                append(",\"version\":").append(analyzer.version?.toString() ?: "null")
                append(",\"origin\":").append(jsonString(if (analyzer.version == null) "installed" else "archive"))
                append('}')
            }
            append(']')
        }

        /** [text] as a JSON string literal, with quotes, backslashes and control characters escaped. */
        fun jsonString(text: String): String = buildString(text.length + 2) {
            append('"')
            for (c in text) {
                when {
                    c == '"' -> append("\\\"")
                    c == '\\' -> append("\\\\")
                    c == '\n' -> append("\\n")
                    c == '\r' -> append("\\r")
                    c == '\t' -> append("\\t")
                    c < ' ' || c == '\u2028' || c == '\u2029' -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
                    else -> append(c)
                }
            }
            append('"')
        }

        /** [text] cut to [MAX_TEXT_CHARS]. A cut never splits a surrogate pair. */
        internal fun clip(text: String): String {
            if (text.length <= MAX_TEXT_CHARS) return text
            val end = if (Character.isHighSurrogate(text[MAX_TEXT_CHARS - 1])) MAX_TEXT_CHARS - 1 else MAX_TEXT_CHARS
            return text.substring(0, end)
        }

        internal fun sat(a: Long, b: Long): Long {
            val sum = a + b
            // Both values are 0 or more here; an overflow turns the sum negative.
            return if (sum < 0) Long.MAX_VALUE else sum
        }
    }
}
