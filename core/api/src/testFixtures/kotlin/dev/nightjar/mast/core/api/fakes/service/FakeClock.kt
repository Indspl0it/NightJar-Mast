package dev.nightjar.mast.core.api.fakes.service

import dev.nightjar.mast.core.api.service.platform.Clock
import kotlin.time.Duration

/**
 * A [Clock] that moves only when the test moves it.
 *
 * [advance] moves both clocks by the same amount, as real time does. [setWall] changes only the
 * wall clock, as a user or a network time update does; the monotonic clock never goes back.
 * Both clocks saturate at [Long.MAX_VALUE] instead of overflowing.
 *
 * @param startElapsedNs The first monotonic time, in nanoseconds since boot.
 * @param startWallMs The first wall-clock time, in UTC epoch milliseconds.
 */
public class FakeClock(
    startElapsedNs: Long = 0L,
    startWallMs: Long = DEFAULT_WALL_MS,
) : Clock {
    init {
        require(startElapsedNs >= 0) { "The monotonic clock cannot start below 0: $startElapsedNs" }
    }

    private val lock = Any()
    private var elapsed = startElapsedNs
    private var wall = startWallMs

    override fun elapsedNs(): Long = synchronized(lock) { elapsed }

    override fun wallMs(): Long = synchronized(lock) { wall }

    /** Moves both clocks forward by [duration]. A negative duration is a programming error. */
    public fun advance(duration: Duration) {
        require(!duration.isNegative()) { "Time cannot go back: $duration" }
        val ns = if (duration.isInfinite()) Long.MAX_VALUE else duration.inWholeNanoseconds
        val ms = if (duration.isInfinite()) Long.MAX_VALUE else duration.inWholeMilliseconds
        synchronized(lock) {
            elapsed = saturatingAdd(elapsed, ns)
            wall = saturatingAdd(wall, ms)
        }
    }

    /** Moves both clocks forward by [ms] milliseconds. */
    public fun advanceMs(ms: Long) {
        require(ms >= 0) { "Time cannot go back: $ms ms" }
        synchronized(lock) {
            elapsed = saturatingAdd(elapsed, if (ms > Long.MAX_VALUE / NS_PER_MS) Long.MAX_VALUE else ms * NS_PER_MS)
            wall = saturatingAdd(wall, ms)
        }
    }

    /** Sets the wall clock to [wallMs], forward or back. The monotonic clock does not change. */
    public fun setWall(wallMs: Long) {
        synchronized(lock) { wall = wallMs }
    }

    private fun saturatingAdd(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    public companion object {
        /** The default start of the wall clock: 2026-01-01T00:00:00Z. */
        public const val DEFAULT_WALL_MS: Long = 1_767_225_600_000L

        private const val NS_PER_MS = 1_000_000L
    }
}
