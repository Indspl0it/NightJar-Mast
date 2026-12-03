package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.model.RegionFileJob

/**
 * The region file jobs that are active now. A region file request is allowed only when its region
 * and build are one of these jobs. The digits of an active job (the build, and any digit in the
 * region id) are allowed in the request even when they are equal to a sensitive value.
 */
public class ActiveJobs(
    public val regionFiles: List<RegionFileJob> = emptyList(),
) {
    public companion object {
        /** The most jobs that are read. More are not used. */
        public const val MAX_JOBS: Int = 256

        /** No active jobs: every region file request is blocked. */
        public val NONE: ActiveJobs = ActiveJobs()
    }
}

/** The source of the active region file jobs. It throws when they cannot be read, which blocks the request. */
public fun interface ActiveRegionJobs {
    /** The active jobs now. */
    public fun current(): ActiveJobs
}
