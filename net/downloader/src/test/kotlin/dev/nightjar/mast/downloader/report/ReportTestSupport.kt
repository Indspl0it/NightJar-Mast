package dev.nightjar.mast.downloader.report

import dev.nightjar.mast.store.api.DownloadRow

/** A fixed test clock: 2026-11-01T00:00:00Z. */
internal const val NOW_MS: Long = 1_793_491_200_000L

/** A `downloads` row of a tile request, [daysAgo] days before [NOW_MS] (fractions allowed). */
internal fun logRow(
    daysAgo: Double = 0.0,
    jobId: String = "job-1",
    purpose: String = "tiles",
    bytesIn: Long = 1_000,
    bytesOut: Long = 0,
    method: String = "GET",
    blockedReason: String? = null,
): DownloadRow = DownloadRow(
    tsMs = NOW_MS - (daysAgo * DAY_MS).toLong(),
    jobId = jobId,
    purpose = purpose,
    host = "tiles.example.org",
    path = "/tiles/10/5/7.pbf",
    method = method,
    bytesIn = bytesIn,
    bytesOut = bytesOut,
    status = if (blockedReason == null) 200 else null,
    blockedReason = blockedReason,
)
