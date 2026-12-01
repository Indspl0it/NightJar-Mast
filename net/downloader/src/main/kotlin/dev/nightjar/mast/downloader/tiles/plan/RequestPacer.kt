package dev.nightjar.mast.downloader.tiles.plan

import kotlin.random.Random

/**
 * Plans when tile requests start. Each gap is random between [minGapMs] and [maxGapMs].
 * A hard cap overrides it: no more than [maxPerSecond] requests start in any 1000 ms window.
 * The fetch job sleeps until each offset. This class never sleeps and never reads a clock.
 */
public class RequestPacer(
    public val minGapMs: Long = 50L,
    public val maxGapMs: Long = 250L,
    public val maxPerSecond: Int = 4,
) {
    init {
        require(minGapMs in 0..maxGapMs) { "Gap range is not valid." }
        require(maxPerSecond >= 1) { "At least one request per second must be allowed." }
    }

    /** A running schedule. Call [nextOffsetMs] once per request. */
    public inner class Session internal constructor(private val random: Random) {
        private val recent = ArrayDeque<Long>()
        private var last: Long = -1L

        /** Start offset of the next request, in milliseconds after the first request. The first offset is 0. */
        public fun nextOffsetMs(): Long {
            var t = if (last < 0) 0L else last + random.nextLong(minGapMs, maxGapMs + 1)
            if (recent.size >= maxPerSecond) t = maxOf(t, recent.first() + WINDOW_MS)
            recent.addLast(t)
            if (recent.size > maxPerSecond) recent.removeFirst()
            last = t
            return t
        }
    }

    /** Starts a schedule that draws its gaps from [random]. */
    public fun newSession(random: Random = Random.Default): Session = Session(random)

    /** Start offsets for [count] requests. */
    public fun offsetsMs(count: Int, random: Random = Random.Default): LongArray {
        require(count >= 0) { "Count must not be negative." }
        val session = newSession(random)
        return LongArray(count) { session.nextOffsetMs() }
    }

    private companion object {
        const val WINDOW_MS = 1000L
    }
}
