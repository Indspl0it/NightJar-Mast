package dev.nightjar.mast.research.replay.data

/** One row of the diff between two analyzer versions. */
sealed interface DiffRow {
    val key: String

    data class OnlyA(val finding: ReplayFinding) : DiffRow {
        override val key: String get() = finding.key
    }

    data class OnlyB(val finding: ReplayFinding) : DiffRow {
        override val key: String get() = finding.key
    }

    data class VerdictChanged(val a: ReplayFinding, val b: ReplayFinding) : DiffRow {
        override val key: String get() = a.key
    }
}

/** The diff of two version results, in time order. Findings with the same key and verdict are equal. */
object ReplayDiff {
    fun of(a: VersionResult, b: VersionResult): List<DiffRow> {
        val byKeyA = a.findings.associateBy { it.key }
        val byKeyB = b.findings.associateBy { it.key }
        val rows = ArrayList<Pair<Long, DiffRow>>()
        byKeyA.forEach { (key, finding) ->
            val other = byKeyB[key]
            when {
                other == null -> rows += finding.atMs to DiffRow.OnlyA(finding)
                other.verdict != finding.verdict -> rows += finding.atMs to DiffRow.VerdictChanged(finding, other)
            }
        }
        byKeyB.forEach { (key, finding) ->
            if (key !in byKeyA) rows += finding.atMs to DiffRow.OnlyB(finding)
        }
        return rows.sortedWith(compareBy({ it.first }, { it.second.key })).map { it.second }
    }
}
