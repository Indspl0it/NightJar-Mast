package dev.nightjar.mast.ui.design.chart.bench

import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The timing of one rendered frame, in nanoseconds. */
internal data class FrameTiming(
    /** Main-thread and render-thread work: input, animation (composition), layout, draw, sync and command issue. */
    val workNanos: Long,
    /** The whole frame, including the wait for the GPU and the buffer swap. */
    val totalNanos: Long,
)

/**
 * Records the frames of one window through the platform frame metrics. Frames are collected on a
 * background thread. [start] clears earlier frames, [stop] removes the listener. The first frame
 * of a window is left out: it includes the window setup.
 *
 * Thread safe: the listener thread adds, the test thread reads after [awaitFrames].
 */
internal class FrameRecorder(private val window: Window) {
    private val lock = ReentrantLock()
    private val recorded = lock.newCondition()
    private val frames = ArrayList<FrameTiming>()
    private var thread: HandlerThread? = null
    private var listener: Window.OnFrameMetricsAvailableListener? = null

    /** Starts the recording. Call it on the main thread. */
    fun start() {
        lock.withLock { frames.clear() }
        val worker = HandlerThread("nj-frame-metrics").apply { start() }
        val newListener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            record(FrameMetrics(metrics))
        }
        window.addOnFrameMetricsAvailableListener(newListener, Handler(worker.looper))
        thread = worker
        listener = newListener
    }

    /** Stops the recording. Call it on the main thread. Safe to call more than once. */
    fun stop() {
        listener?.let { window.removeOnFrameMetricsAvailableListener(it) }
        listener = null
        thread?.quitSafely()
        thread = null
    }

    /** The frames recorded so far. */
    fun frames(): List<FrameTiming> = lock.withLock { frames.toList() }

    /**
     * Waits until at least [count] frames are recorded, or [timeoutMillis] passes. Returns the
     * frames recorded at that point.
     */
    fun awaitFrames(count: Int, timeoutMillis: Long): List<FrameTiming> {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        lock.withLock {
            while (frames.size < count) {
                val left = deadline - System.nanoTime()
                if (left <= 0) break
                recorded.await(left, TimeUnit.NANOSECONDS)
            }
            return frames.toList()
        }
    }

    private fun record(metrics: FrameMetrics) {
        if (metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1L) return
        val work = WORK_METRICS.sumOf { metrics.getMetric(it).coerceAtLeast(0L) }
        val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION).coerceAtLeast(work)
        lock.withLock {
            if (frames.size < MAX_FRAMES) frames += FrameTiming(work, total)
            recorded.signalAll()
        }
    }

    private companion object {
        /** Frames kept at most. A run needs far fewer; the cap bounds memory if a chart animates without end. */
        const val MAX_FRAMES = 10_000

        val WORK_METRICS = intArrayOf(
            FrameMetrics.INPUT_HANDLING_DURATION,
            FrameMetrics.ANIMATION_DURATION,
            FrameMetrics.LAYOUT_MEASURE_DURATION,
            FrameMetrics.DRAW_DURATION,
            FrameMetrics.SYNC_DURATION,
            FrameMetrics.COMMAND_ISSUE_DURATION,
        )
    }
}

/** Summary of measured frames, in milliseconds. */
internal data class FrameStats(
    val count: Int,
    val medianWorkMs: Double,
    val p90WorkMs: Double,
    val maxWorkMs: Double,
    val medianTotalMs: Double,
) {
    companion object {
        fun of(frames: List<FrameTiming>): FrameStats {
            require(frames.isNotEmpty()) { "No frame was recorded" }
            val work = frames.map { it.workNanos }.sorted()
            val total = frames.map { it.totalNanos }.sorted()
            return FrameStats(
                count = frames.size,
                medianWorkMs = ms(percentile(work, 50)),
                p90WorkMs = ms(percentile(work, 90)),
                maxWorkMs = ms(work.last()),
                medianTotalMs = ms(percentile(total, 50)),
            )
        }

        /** Nearest-rank percentile of a sorted, non-empty list. */
        internal fun percentile(sorted: List<Long>, percent: Int): Long {
            val rank = Math.ceil(percent / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }

        private fun ms(nanos: Long): Double = nanos / 1_000_000.0
    }
}
