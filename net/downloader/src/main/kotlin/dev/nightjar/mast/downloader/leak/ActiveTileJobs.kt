package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.model.TileBoxJob

/**
 * The tile jobs that are active now. A map tile request is allowed only when its tile lies inside
 * one of their boxes. The numbers of these jobs (tile coordinates and box edges) are allowed in a
 * request even when they are equal to a sensitive value.
 */
public class ActiveJobs(
    public val tileBoxes: List<TileBoxJob> = emptyList(),
) {
    public companion object {
        /** The most jobs that are read. More are not used. */
        public const val MAX_JOBS: Int = 256

        /** No active jobs: every map tile request is blocked. */
        public val NONE: ActiveJobs = ActiveJobs()
    }
}

/** The source of the active tile jobs. It throws when they cannot be read, which blocks the request. */
public fun interface ActiveTileJobs {
    /** The active jobs now. */
    public fun current(): ActiveJobs
}
