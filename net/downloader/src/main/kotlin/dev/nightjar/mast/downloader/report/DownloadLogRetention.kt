package dev.nightjar.mast.downloader.report

import dev.nightjar.mast.store.api.RetentionRule
import kotlin.time.Duration.Companion.days

/**
 * The retention rule of the download log: the retention job deletes `downloads` rows older than
 * 90 days.
 *
 * The rows are not user data and no pin keeps them. The app adds [rule] to the set of retention
 * rules (Hilt `@IntoSet`), because this module has no dependency injection of its own.
 */
object DownloadLogRetention {
    /** The age limit of a `downloads` row, in days. */
    const val RETENTION_DAYS: Int = 90

    /** The rule for the `downloads` table, by the request time `ts_ms`. */
    val rule: RetentionRule = RetentionRule(
        table = "downloads",
        timeColumn = "ts_ms",
        window = RETENTION_DAYS.days,
        pinAware = false,
    )
}
