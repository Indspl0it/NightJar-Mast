package dev.nightjar.mast.store.api

/** The result of a conditional write of a `replay_runs` row. */
sealed interface ReplayRunWrite {
    /** The row was in an expected state and now holds the new values. */
    data object Done : ReplayRunWrite

    /** No row with that ID exists. Nothing was written. */
    data object Missing : ReplayRunWrite

    /** The row was in [state], which the write did not expect. Nothing was written. */
    data class Conflict(val state: String) : ReplayRunWrite
}

/**
 * Conditional writes of replay runs. Each call reads the stored state and writes in one
 * transaction, so a cancel and a segment commit never both win.
 */
interface ReplayRunWrites {
    /** Replaces the run with the ID of [row] when its stored state is in [expected] ([ReplayState] keys). */
    suspend fun replaceIf(row: ReplayRunRow, expected: Set<String>): ReplayRunWrite

    /**
     * When the stored state of run `row.id` is in [expected]: inserts [findings] as findings of that
     * replay run (their incident is always empty) and replaces the run row with [row]. Otherwise it
     * writes nothing.
     */
    suspend fun commitSegment(row: ReplayRunRow, findings: List<FindingRow>, expected: Set<String>): ReplayRunWrite
}
