package dev.nightjar.mast.app.wiring.recorder

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * One bounded queue of store writes that the batching writer has no row type for: network type span
 * changes, and the cell aggregate updates of neighbour sightings.
 *
 * - [offer] never suspends. It returns false when the queue is full, counts the drop and reports
 *   its time to [onDrop], so a dropped write shows as a writer overflow gap.
 * - One coroutine in [scope] runs the writes one at a time, in the order of [offer]. So the span
 *   changes of a SIM are applied in order.
 * - A write that throws is counted in [failures]. The next write still runs.
 *
 * @param scope the scope of the writer coroutine. The queue runs until it is cancelled.
 * @param capacity the writes that may wait.
 * @param onDrop gets the wall-clock time of each dropped write. It must not suspend or throw.
 */
class SequentialStoreQueue(
    scope: CoroutineScope,
    capacity: Int = DEFAULT_CAPACITY,
    private val onDrop: (tsMs: Long) -> Unit,
) {
    init {
        require(capacity in 1..MAX_CAPACITY) { "The queue must hold 1 to $MAX_CAPACITY writes" }
    }

    private class Write(val tsMs: Long, val block: suspend () -> Unit)

    private val channel = Channel<Write>(capacity)
    private val dropped = AtomicLong()
    private val failed = AtomicLong()
    private val done = AtomicLong()

    /** Writes that did not fit in the queue. */
    val drops: Long get() = dropped.get()

    /** Writes that threw. */
    val failures: Long get() = failed.get()

    /** Writes that ran without an error. */
    val completed: Long get() = done.get()

    init {
        scope.launch {
            for (write in channel) {
                try {
                    write.block()
                    done.incrementAndGet()
                } catch (cancelled: CancellationException) {
                    // Only the end of the queue scope stops the queue. A cancellation that comes
                    // from inside one write (for example a timeout in a DAO call) is a failure of
                    // that write, and the next write still runs.
                    if (!currentCoroutineContext().isActive) throw cancelled
                    failed.incrementAndGet()
                } catch (_: Exception) {
                    failed.incrementAndGet()
                }
            }
        }
    }

    /** Queues [block], a write for a row with the wall-clock time [tsMs]. Returns false when it was dropped. */
    fun offer(tsMs: Long, block: suspend () -> Unit): Boolean {
        if (channel.trySend(Write(tsMs, block)).isSuccess) return true
        dropped.incrementAndGet()
        try {
            onDrop(tsMs)
        } catch (_: RuntimeException) {
            // A drop report never stops the caller.
        }
        return false
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 2_048
        const val MAX_CAPACITY: Int = 65_536
    }
}
