package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.model.TileBoxJob
import dev.nightjar.mast.downloader.tiles.plan.BoxPlan

/**
 * The tile boxes that are downloading now, as the leak scanner sees them. A tile fetch run adds
 * its plan before the first request and removes it after the last one. So the scanner allows a
 * map tile only while a run of a box that holds it is under way.
 *
 * Each zoom of a plan becomes one or more [TileBoxJob] rectangles of at most
 * [TileBoxJob.MAX_TILES] tiles. The scanner reads at most [ActiveJobs.MAX_JOBS] of them; a tile
 * outside those is blocked, which is the safe side.
 */
public class RunningTileJobs : ActiveTileJobs {

    /** The handle of one added plan. */
    public class Token internal constructor(internal val jobs: List<TileBoxJob>)

    private val lock = Any()
    private val running = ArrayList<Token>()

    /** Adds the boxes of [plan]. Pass the result to [remove] when the run ends. */
    public fun add(plan: BoxPlan): Token {
        val token = Token(jobsOf(plan))
        synchronized(lock) { running += token }
        return token
    }

    /**
     * Adds the world tile (zoom 0, x 0, y 0). The fetch job asks for it once to check that the tile
     * path matches the host. It holds no place: it is the same tile for every phone. Add it before
     * the plan, so the job cap never cuts it. Pass the result to [remove] when the run ends.
     */
    public fun addWorldTile(): Token {
        val token = Token(listOfNotNull(TileBoxJob.of(0, 0..0, 0..0)))
        synchronized(lock) { running.add(0, token) }
        return token
    }

    /** Removes the boxes that [add] returned [token] for. A second call does nothing. */
    public fun remove(token: Token) {
        synchronized(lock) { running.remove(token) }
    }

    override fun current(): ActiveJobs = synchronized(lock) {
        ActiveJobs(tileBoxes = running.flatMap { it.jobs }.take(ActiveJobs.MAX_JOBS))
    }

    internal companion object {
        /** Rectangles that hold every tile of [plan], one zoom at a time, each within the tile cap. */
        fun jobsOf(plan: BoxPlan): List<TileBoxJob> {
            val jobs = ArrayList<TileBoxJob>()
            for ((zoom, tiles) in plan.tiles.groupBy { it.z }.toSortedMap()) {
                val xs = tiles.minOf { it.x }..tiles.maxOf { it.x }
                val ys = tiles.minOf { it.y }..tiles.maxOf { it.y }
                val maxSide = TileBoxJob.MAX_TILES.toInt()
                for (x0 in xs step maxSide) {
                    val x1 = minOf(xs.last, x0 + maxSide - 1)
                    val rows = maxOf(1, maxSide / (x1 - x0 + 1))
                    for (y0 in ys step rows) {
                        val y1 = minOf(ys.last, y0 + rows - 1)
                        TileBoxJob.of(zoom, x0..x1, y0..y1)?.let { jobs += it }
                        if (jobs.size >= ActiveJobs.MAX_JOBS) return jobs
                    }
                }
            }
            return jobs
        }
    }
}
