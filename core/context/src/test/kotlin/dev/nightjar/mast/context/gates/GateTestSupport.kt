package dev.nightjar.mast.context.gates

import dev.nightjar.mast.core.api.service.platform.Clock

/** A base time well after boot, so that the boot attach window is over. */
internal const val T: Long = 60L * GateTiming.MINUTE_NS

internal const val S: Long = GateTiming.SECOND_NS
internal const val M: Long = GateTiming.MINUTE_NS

/** A clock that the test moves. */
internal class TestClock(var elapsed: Long = T, var wall: Long = 1_800_000_000_000L) : Clock {
    override fun elapsedNs(): Long = elapsed

    override fun wallMs(): Long = wall
}
