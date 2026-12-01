package dev.nightjar.mast.research.testrule.corpus

/** How far outside a labelled interval a finding still counts, in milliseconds. */
const val MATCH_SLACK_MS: Long = 5_000

/**
 * One analyzer version that a corpus run can replay.
 *
 * @property signalIds The signals this version can report. Only attack labels that name one of
 *   them count for its recall.
 */
data class AnalyzerVersion(val analyzerId: String, val version: Int, val signalIds: Set<String>) {
    val key: String get() = "$analyzerId@$version"
}

/**
 * One finding from a replay.
 *
 * @property atMs The finding time in trace milliseconds, on the same clock as the labels.
 */
data class CorpusFinding(
    val traceId: Long,
    val analyzerId: String,
    val analyzerVersion: Int,
    val signalId: String,
    val atMs: Long,
)

/**
 * The score of one analyzer version over the corpus.
 *
 * [tp] counts the attack labels that the version found: a finding counts for a label when its time
 * is inside the label interval, with [MATCH_SLACK_MS] on each side, and the label names its
 * signal. More findings on the same label count once. [fp] counts the findings that match no
 * attack label, also findings inside a benign label. [fn] counts the relevant attack labels with
 * no finding. [precision] and [recall] are null when their denominator is zero, so that "no data"
 * never reads as a perfect score.
 */
data class CorpusScore(
    val analyzerId: String,
    val analyzerVersion: Int,
    val tp: Int,
    val fp: Int,
    val fn: Int,
) {
    val precision: Double? get() = ratio(tp, tp + fp)
    val recall: Double? get() = ratio(tp, tp + fn)

    private fun ratio(num: Int, den: Int): Double? = if (den <= 0) null else num.toDouble() / den
}

/** One trace with its labels, for scoring. */
data class LabelledTrace(val traceId: Long, val labels: List<CorpusLabel>)

/**
 * Scores every version in [analyzers] over [traces] with [findings]. A finding for a trace or a
 * version not in the lists is ignored. The result keeps the order of [analyzers].
 */
fun scoreCorpus(
    analyzers: List<AnalyzerVersion>,
    traces: List<LabelledTrace>,
    findings: List<CorpusFinding>,
): List<CorpusScore> {
    val byTrace = traces.associateBy { it.traceId }
    return analyzers.distinctBy { it.key }.map { version ->
        val own = findings.filter {
            it.analyzerId == version.analyzerId && it.analyzerVersion == version.version && it.traceId in byTrace
        }
        var tp = 0
        var fp = 0
        var fn = 0
        traces.forEach { trace ->
            val hit = HashSet<Int>()
            own.filter { it.traceId == trace.traceId }.forEach { finding ->
                val matches = trace.labels.withIndex().filter { (_, label) -> matches(finding, label) }
                if (matches.isEmpty()) fp++ else matches.forEach { hit += it.index }
            }
            // A label that the version found is relevant even when its signal list is incomplete.
            trace.labels.forEachIndexed { index, label ->
                val relevant = label.attack && (index in hit || label.signalIds.any { it in version.signalIds })
                if (relevant) {
                    if (index in hit) tp++ else fn++
                }
            }
        }
        CorpusScore(version.analyzerId, version.version, tp, fp, fn)
    }
}

private fun matches(finding: CorpusFinding, label: CorpusLabel): Boolean {
    if (!label.attack || finding.signalId !in label.signalIds) return false
    val from = label.fromMs.saturatingMinus(MATCH_SLACK_MS)
    val to = label.toMs.saturatingPlus(MATCH_SLACK_MS)
    return finding.atMs in from..to
}

private fun Long.saturatingMinus(d: Long): Long = if (this < Long.MIN_VALUE + d) Long.MIN_VALUE else this - d

private fun Long.saturatingPlus(d: Long): Long = if (this > Long.MAX_VALUE - d) Long.MAX_VALUE else this + d
