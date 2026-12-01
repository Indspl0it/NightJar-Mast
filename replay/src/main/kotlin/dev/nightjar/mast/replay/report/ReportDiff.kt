package dev.nightjar.mast.replay.report

/**
 * One incident that both reports have, with different details.
 *
 * @property changes the names of the fields that differ, sorted.
 */
data class ChangedIncident(val a: ReportIncident, val b: ReportIncident, val changes: List<String>)

/**
 * The findings of one analyzer in two reports.
 *
 * @property versionA the version in report A, or null when it did not run there.
 * @property findingsA its findings in report A, 0 when it did not run.
 */
data class AnalyzerDelta(
    val id: String,
    val versionA: Int?,
    val versionB: Int?,
    val findingsA: Long,
    val findingsB: Long,
)

/**
 * The difference between two reports, for example two analyzer versions over one capture.
 *
 * @property onlyA incidents that only report A has.
 * @property onlyB incidents that only report B has.
 * @property changed incidents that both have, with other details.
 * @property analyzers analyzers whose version or finding count differs.
 */
data class ReportDiffResult(
    val onlyA: List<ReportIncident>,
    val onlyB: List<ReportIncident>,
    val changed: List<ChangedIncident>,
    val analyzers: List<AnalyzerDelta>,
) {
    /** True when the reports give the same incidents and the same analyzer findings. */
    val same: Boolean get() = onlyA.isEmpty() && onlyB.isEmpty() && changed.isEmpty() && analyzers.isEmpty()
}

/**
 * Compares two reports.
 *
 * Two incidents are the same incident when they have the same SIM slots, type and cluster, and
 * their time ranges overlap. Each incident pairs with at most one other, the earliest first. The
 * fields of a pair that differ are listed by name. The incident times and the fold count can
 * differ between versions without making the incident a new one.
 */
object ReportDiff {
    fun diff(a: ReplayReport, b: ReplayReport): ReportDiffResult {
        val freeB = b.incidents.sortedWith(ReplayReport.INCIDENT_ORDER).toMutableList()
        val onlyA = ArrayList<ReportIncident>()
        val changed = ArrayList<ChangedIncident>()
        for (left in a.incidents.sortedWith(ReplayReport.INCIDENT_ORDER)) {
            val index = freeB.indexOfFirst { sameIncident(left, it) }
            if (index < 0) {
                onlyA += left
                continue
            }
            val right = freeB.removeAt(index)
            val changes = changesOf(left, right)
            if (changes.isNotEmpty()) changed += ChangedIncident(left, right, changes)
        }
        return ReportDiffResult(onlyA, freeB, changed, analyzerDeltas(a, b))
    }

    private fun sameIncident(x: ReportIncident, y: ReportIncident): Boolean =
        x.sims == y.sims && x.type == y.type && x.cluster == y.cluster &&
            x.range.startNs <= y.range.endNs && y.range.startNs <= x.range.endNs

    private fun changesOf(x: ReportIncident, y: ReportIncident): List<String> = buildList {
        if (x.verdict != y.verdict) add("verdict")
        if (x.gates != y.gates) add("gates")
        if (x.signals != y.signals) add("signals")
        if (x.count != y.count) add("count")
        if (x.range != y.range) add("range")
    }.sorted()

    private fun analyzerDeltas(a: ReplayReport, b: ReplayReport): List<AnalyzerDelta> {
        // One lane runs one version of an analyzer, so a report has at most one entry per ID.
        // A report from another source with two entries keeps the first.
        val left = a.analyzers.groupBy { it.id }.mapValues { it.value.first() }
        val right = b.analyzers.groupBy { it.id }.mapValues { it.value.first() }
        return (left.keys + right.keys).sorted().mapNotNull { id ->
            val x = left[id]
            val y = right[id]
            if (x != null && y != null && x.version == y.version && x.findings == y.findings) return@mapNotNull null
            AnalyzerDelta(id, x?.version, y?.version, x?.findings ?: 0L, y?.findings ?: 0L)
        }
    }
}
