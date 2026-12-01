package dev.nightjar.mast.quality.overload

import dev.nightjar.mast.core.api.event.EventBus
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * Puts synthetic test events on the event bus for the device tests.
 *
 * Each event is a [GenericEvent] with the type [TYPE_LOAD] (work for the busy analyzer) or
 * [TYPE_PROBE] (a marker that only shows that events reach the store). The events hold no
 * identifier and no location. No analyzer of the app reads these types, except the busy
 * analyzer, which reads only [TYPE_LOAD].
 *
 * The sequence numbers start at a base far above the counters of the other app producers and
 * include the start time, so they never repeat a stored (boot, source, sequence) key.
 *
 * @param bus The event bus.
 * @param elapsedNs The elapsed-realtime clock, in nanoseconds.
 * @param wallMs The wall clock, in UTC epoch milliseconds.
 */
public class OverloadLoad(
    private val bus: EventBus,
    private val elapsedNs: () -> Long,
    private val wallMs: () -> Long,
) {
    private val seq = AtomicLong(seqBase(wallMs()))

    /** What a publication did. */
    public data class Report(val offered: Long, val accepted: Long, val refused: Long)

    /**
     * Publishes [count] events of [type] on [sim] at once with [EventBus.tryPublish]. Never waits.
     *
     * @throws IllegalArgumentException when [count] is not in 1..[MAX_BURST] or [type] or [sim]
     *   is not allowed.
     */
    public fun burst(type: String, sim: Int, count: Int): Report {
        checkTarget(type, sim)
        require(count in 1..MAX_BURST) { "A burst holds 1 to $MAX_BURST events: $count" }
        var accepted = 0L
        repeat(count) { if (bus.tryPublish(event(type, sim))) accepted++ }
        return Report(count.toLong(), accepted, count - accepted)
    }

    /**
     * Publishes events of [type] on [sim] at [ratePerSecond] for [durationMs], in steps of
     * [STEP_MS]. It never waits for the bus: a full bus refuses the event and the refusal is
     * counted. It stops early when the calling coroutine is cancelled.
     *
     * @throws IllegalArgumentException when a value is out of its range.
     */
    public suspend fun run(type: String, sim: Int, ratePerSecond: Int, durationMs: Long): Report {
        checkTarget(type, sim)
        require(ratePerSecond in 1..MAX_RATE_PER_SECOND) { "The rate must be 1 to $MAX_RATE_PER_SECOND per second" }
        require(durationMs in 1..OverloadSwitch.MAX_DURATION_MS) {
            "The duration must be 1 to ${OverloadSwitch.MAX_DURATION_MS} ms"
        }
        val total = ratePerSecond.toLong() * durationMs / MS_PER_SECOND
        val startNs = elapsedNs()
        var offered = 0L
        var accepted = 0L
        while (offered < total && coroutineContext.isActive) {
            val elapsedMs = ((elapsedNs() - startNs) / NS_PER_MS).coerceAtLeast(0L)
            // The events that are due by now, at most the total.
            val due = minOf(total, ratePerSecond.toLong() * (elapsedMs + STEP_MS) / MS_PER_SECOND)
            while (offered < due) {
                offered++
                if (bus.tryPublish(event(type, sim))) accepted++
            }
            if (offered < total) delay(STEP_MS)
        }
        return Report(offered, accepted, offered - accepted)
    }

    private fun event(type: String, sim: Int): NormalizedEvent = NormalizedEvent(
        seq = seq.incrementAndGet(),
        ts_elapsed_ns = elapsedNs().coerceAtLeast(0L),
        sim = sim,
        source = Source.SOURCE_APP,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = BACKEND,
        ts_wall_ms = wallMs().coerceAtLeast(0L),
        generic_event = GenericEvent(type = type, fields = emptyMap()),
    )

    private fun checkTarget(type: String, sim: Int) {
        require(type == TYPE_LOAD || type == TYPE_PROBE) { "Only the types $TYPE_LOAD and $TYPE_PROBE are allowed" }
        require(sim in 0..MAX_SIM) { "The SIM index must be 0 to $MAX_SIM: $sim" }
    }

    public companion object {
        /** The type of a load event. The busy analyzer works on each one while its switch is on. */
        public const val TYPE_LOAD: String = "quality.overload.load"

        /** The type of a probe event. Nothing works on it. */
        public const val TYPE_PROBE: String = "quality.probe"

        /** The backend name of the test events. */
        public const val BACKEND: String = "quality"

        /** The most events of one burst. */
        public const val MAX_BURST: Int = 1_000

        /** The highest rate of [run]. */
        public const val MAX_RATE_PER_SECOND: Int = 2_000

        /** The highest SIM index. */
        public const val MAX_SIM: Int = 1

        /** The pacing step of [run]. */
        public const val STEP_MS: Long = 10L

        private const val MS_PER_SECOND = 1_000L
        private const val NS_PER_MS = 1_000_000L

        // Bit 62 keeps the numbers above every counter of the other app producers, whose numbers
        // are small counters or wall-clock milliseconds. The start time in the low bits keeps two
        // runs apart: 65,536 numbers per millisecond of start time.
        private const val SEQ_FLAG = 1L shl 62
        private const val START_SHIFT = 16
        private const val START_MASK = (1L shl 45) - 1L

        internal fun seqBase(startWallMs: Long): Long =
            SEQ_FLAG or ((startWallMs.coerceAtLeast(0L) and START_MASK) shl START_SHIFT)
    }
}
