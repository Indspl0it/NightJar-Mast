package dev.nightjar.mast.store.api

import kotlin.time.Duration

/**
 * One retention rule. Modules contribute rules with Hilt `@IntoSet`. The retention job deletes
 * rows of [table] whose [timeColumn] is older than [window], and then the oldest rows until the
 * table is under [capBytes] when a cap is set.
 *
 * Table and column names go into SQL, so the constructor accepts only plain lower-case
 * identifiers.
 */
data class RetentionRule(
    val table: String,
    val timeColumn: String,
    /** Age limit. [Duration.INFINITE] for a rule that only caps size. */
    val window: Duration,
    /** True when rows inside a pin are kept whatever their age. */
    val pinAware: Boolean,
    /** Size cap in bytes, or null for no cap. */
    val capBytes: Long? = null,
) {
    init {
        require(IDENTIFIER.matches(table)) { "Table name must be a plain lower-case identifier: $table" }
        require(IDENTIFIER.matches(timeColumn)) { "Column name must be a plain lower-case identifier: $timeColumn" }
        require(window.isPositive()) { "Window must be positive: $window" }
        require(capBytes == null || capBytes > 0) { "Size cap must be positive: $capBytes" }
        require(window.isFinite() || capBytes != null) { "A rule needs a finite window or a size cap" }
    }

    /** Rows with a time before this value are older than the window at [nowMs]. */
    fun cutoffMs(nowMs: Long): Long =
        if (window.isInfinite()) Long.MIN_VALUE else nowMs - window.inWholeMilliseconds

    private companion object {
        val IDENTIFIER = Regex("^[a-z][a-z0-9_]{0,62}$")
    }
}
