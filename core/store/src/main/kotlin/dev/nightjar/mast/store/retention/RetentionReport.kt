package dev.nightjar.mast.store.retention

/** How a retention run ended. */
enum class RetentionOutcome {
    /** Every rule ran. Some rules can be skipped; see [RuleResult.skipped]. */
    COMPLETED,

    /** Another run was in progress. This call did nothing. */
    ALREADY_RUNNING,

    /** The wall clock is not valid. Nothing was deleted. */
    CLOCK_INVALID,

    /**
     * A database error stopped the run. Batches that committed before the error stay deleted and
     * counted. The next run continues from the database state.
     */
    FAILED,
}

/** Why a rule did not run. Unknown never reads safe: a rule that cannot be checked deletes nothing. */
enum class SkipReason {
    /** The schema does not age or cap this table (for example the journal or the backups). */
    NOT_RETAINED_BY_SCHEMA,

    /** The table does not exist in the database. */
    TABLE_MISSING,

    /** The time column does not exist in the table. */
    TIME_COLUMN_MISSING,

    /** The schema keeps rows that incidents name, and the executor cannot find that link here. */
    INCIDENT_LINK_UNKNOWN,
}

/** What one rule did. */
data class RuleResult(
    val table: String,
    val timeColumn: String,
    val deletedByAge: Long = 0,
    val deletedByCap: Long = 0,
    val freedBytes: Long = 0,
    val skipped: SkipReason? = null,
)

/** Why the total cap trim did not run, or did not reach its target. */
enum class TrimStatus {
    /** No storage budget is set. */
    NOT_CONFIGURED,

    /** The data size could not be measured, so nothing was trimmed. */
    USAGE_UNKNOWN,

    /** The data is below the start of the trim. */
    BELOW_START,

    /** The estimate reached the target. */
    REACHED_TARGET,

    /** Every row that may be trimmed is gone, and the estimate is still above the target. */
    NOTHING_LEFT,
}

/** What the total cap trim did. */
data class TrimResult(
    val status: TrimStatus,
    val usedBytes: Long? = null,
    val deletedCaptureSlices: Long = 0,
    val deletedOtherRows: Long = 0,
    val freedBytes: Long = 0,
)

/**
 * The result of one retention run. Byte counts are estimates: the stored file size for capture
 * slices, and the length of the column values for other rows. The database file shrinks only after
 * `VACUUM`. Until then the space is used again for new rows.
 */
data class RetentionReport(
    val outcome: RetentionOutcome,
    val nowMs: Long? = null,
    val clockAdjustment: ClockAdjustment = ClockAdjustment.NONE,
    /** True when the last run did not end (the process died or the run was cancelled). */
    val resumedAfterInterruption: Boolean = false,
    val rules: List<RuleResult> = emptyList(),
    val trim: TrimResult? = null,
    val deletedRows: Long = 0,
    val freedBytes: Long = 0,
    /** Capture files deleted, also files left from an earlier run. */
    val filesDeleted: Long = 0,
    /** Capture files that could not be deleted. They stay in the list and the next run tries again. */
    val fileDeleteFailures: Long = 0,
    /** Capture file names that were not plain names. Their rows are gone, the files were not touched. */
    val unsafeFileNames: Long = 0,
    val error: String? = null,
)

/** The rows and bytes that a rule set would delete now, for the confirmation before a change. */
data class RetentionPreview(
    val rows: Long,
    val bytes: Long,
    val rules: List<RuleResult>,
    val nowMs: Long?,
)

/** The state of the last run, for the Health screen. */
data class RetentionRunState(
    val status: RunStatus,
    val startedMs: Long?,
    val finishedMs: Long?,
    val deletedRows: Long,
    val freedBytes: Long,
)

/** The status of the last run. */
enum class RunStatus {
    NEVER,
    RUNNING,
    COMPLETED,

    /** The run did not end: the process died or the run was cancelled. */
    INTERRUPTED,
    FAILED,

    /** The stored value is not one this version knows. */
    UNKNOWN,
}
