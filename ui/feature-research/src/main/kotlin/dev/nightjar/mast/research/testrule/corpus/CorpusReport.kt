package dev.nightjar.mast.research.testrule.corpus

import java.time.Instant

/** The report format version in the exported JSON. */
const val REPORT_FORMAT: Int = 1

/**
 * The corpus report as JSON, for the share sheet. It lists each trace (file name, origin, hash,
 * label counts) and each analyzer version score of [run]. It holds no capture bytes and no label
 * times, so it carries no identifiers from the captures. A null precision or recall is written as
 * null, never as zero.
 */
fun corpusReportJson(run: CorpusRun, traces: List<CorpusTrace>): String {
    val used = traces.filter { it.id in run.traceIds }
    return buildString {
        append("{\n")
        append("  \"format\": ").append(REPORT_FORMAT).append(",\n")
        append("  \"run_id\": ").append(run.runId).append(",\n")
        append("  \"run_at\": ").append(MiniJson.quote(Instant.ofEpochMilli(run.runAtMs).toString())).append(",\n")
        append("  \"match_slack_ms\": ").append(MATCH_SLACK_MS).append(",\n")
        append("  \"traces\": [")
        used.forEachIndexed { i, trace ->
            append(if (i == 0) "\n" else ",\n")
            append("    {\"name\": ").append(MiniJson.quote(trace.name))
            append(", \"origin\": ").append(MiniJson.quote(trace.origin.key))
            append(", \"format\": ").append(MiniJson.quote(trace.format.extension))
            append(", \"sha256\": ").append(MiniJson.quote(trace.sha256))
            append(", \"attack_labels\": ").append(trace.labels.count { it.attack })
            append(", \"benign_labels\": ").append(trace.labels.count { !it.attack })
            append("}")
        }
        append(if (used.isEmpty()) "],\n" else "\n  ],\n")
        append("  \"results\": [")
        run.scores.forEachIndexed { i, score ->
            append(if (i == 0) "\n" else ",\n")
            append("    {\"analyzer\": ").append(MiniJson.quote(score.analyzerId))
            append(", \"version\": ").append(score.analyzerVersion)
            append(", \"tp\": ").append(score.tp)
            append(", \"fp\": ").append(score.fp)
            append(", \"fn\": ").append(score.fn)
            append(", \"precision\": ").append(number(score.precision))
            append(", \"recall\": ").append(number(score.recall))
            append("}")
        }
        append(if (run.scores.isEmpty()) "]\n" else "\n  ]\n")
        append("}\n")
    }
}

private fun number(value: Double?): String =
    if (value == null || !value.isFinite()) "null" else "%.4f".format(java.util.Locale.ROOT, value)
