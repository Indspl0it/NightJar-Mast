package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.model.RegionFileJob

/**
 * The region file jobs that are downloading now, as the leak scanner sees them. A download adds its
 * job before the first request and removes it after the last one. So the scanner allows a region
 * file request only while a download of that region and build is under way.
 *
 * The scanner reads at most [ActiveJobs.MAX_JOBS] jobs; a request for a job outside those is blocked,
 * which is the safe side.
 */
public class RunningRegionJobs : ActiveRegionJobs {

    /** The handle of one added job. */
    public class Token internal constructor(internal val job: RegionFileJob)

    private val lock = Any()
    private val running = ArrayList<Token>()

    /** Adds [job]. Pass the result to [remove] when the download ends. */
    public fun add(job: RegionFileJob): Token {
        val token = Token(job)
        synchronized(lock) { running += token }
        return token
    }

    /** Removes the job that [add] returned [token] for. A second call does nothing. */
    public fun remove(token: Token) {
        synchronized(lock) { running.remove(token) }
    }

    /** True while a download of the region [regionId] and [build] runs. */
    public fun isRunning(regionId: String, build: String): Boolean = synchronized(lock) {
        running.any { it.job.regionId == regionId && it.job.build == build }
    }

    override fun current(): ActiveJobs = synchronized(lock) {
        ActiveJobs(regionFiles = running.map { it.job }.take(ActiveJobs.MAX_JOBS))
    }
}
