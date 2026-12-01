package dev.nightjar.mast.recorder.capture

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import dev.nightjar.mast.recorder.slice.QmdlSliceWriter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine

/** The on-demand part of the slice writer. [QmdlSliceWriter] gives it through [of]. */
interface OnDemandSlices {
    /** True while an on-demand slice is written. */
    val running: StateFlow<Boolean>

    /**
     * Starts an on-demand slice from [lookBackMs] in the past until [stop] or [maxDurationMs].
     * Returns false when the writer does not run, the raw modem log is not available, or a slice
     * runs already.
     */
    fun start(lookBackMs: Long, maxDurationMs: Long): Boolean

    /** Ends the running slice now. Returns false when none runs. */
    fun stop(): Boolean

    companion object {
        /** The on-demand part of [writer]. */
        fun of(writer: QmdlSliceWriter): OnDemandSlices = object : OnDemandSlices {
            override val running: StateFlow<Boolean> get() = writer.onDemandRunning

            override fun start(lookBackMs: Long, maxDurationMs: Long): Boolean =
                writer.startOnDemand(lookBackMs, maxDurationMs)

            override fun stop(): Boolean = writer.stopOnDemand()
        }
    }
}

/** The research mode flag. The app joins it to the stored research mode, which fails closed. */
fun interface ResearchModeFlag {
    /** True while research mode is on. A value that is not known is false. */
    fun on(): StateFlow<Boolean>
}

/** The system notice of a running capture. The app joins it to the research notice of the alerts. */
interface CaptureNotice {
    /** Shows the notice: a capture runs until [endsAtMs] at the latest (wall clock). */
    fun show(endsAtMs: Long)

    /** Removes the notice. */
    fun hide()
}

/** The state of the on-demand capture, for the Research screen. */
sealed interface CaptureState {
    /** No capture runs. */
    data object Idle : CaptureState

    /**
     * A capture runs.
     *
     * @property startedMs when the user started it, wall clock.
     * @property fromMs the earliest time the slice can hold: up to 30 minutes before the start, as
     *   far as the ring holds.
     * @property endsAtMs when it ends at the latest: 60 minutes after the start.
     */
    data class Running(val startedMs: Long, val fromMs: Long, val endsAtMs: Long) : CaptureState
}

/** The result of [OnDemandCapture.start]. */
enum class CaptureStartResult {
    /** The capture started. */
    STARTED,

    /** A capture runs already. Nothing changed. */
    ALREADY_RUNNING,

    /** Research mode is off. Nothing started. */
    RESEARCH_MODE_OFF,

    /** Monitoring is off, or the raw modem log is not available on this phone. Nothing started. */
    NOT_AVAILABLE,
}

/**
 * The on-demand capture of the raw modem log, for research mode.
 *
 * - [start] needs research mode on. It starts a slice from up to [LOOK_BACK_MS] in the past (as
 *   far as the ring holds) that ends at [stop] or after [MAX_DURATION_MS]. The slice belongs to no
 *   incident and is listed with the reason "on demand".
 * - When research mode goes off, a running capture stops and keeps what it holds.
 * - [state] gives the running state for the Research screen. While a capture runs, the system
 *   notice shows. It goes away when the slice ends for any reason (stop, time limit, monitoring
 *   off, a write failure).
 * - The capture only reads the bridge ring. It changes no radio or modem state, so it does not
 *   wait for the end of a call.
 *
 * [run] must run (in the recorder scope) for the research mode watch and the end of the state.
 * Process kill: the slice writer sets the unfinished slice to failed at the next start, and the
 * state starts as idle.
 */
class OnDemandCapture(
    private val slices: OnDemandSlices,
    private val research: ResearchModeFlag,
    private val notice: CaptureNotice,
    private val clock: Clock,
) : RecorderComponent {
    override val name: String = "on_demand_capture"

    private val lock = Any()
    private val mutableState = MutableStateFlow<CaptureState>(CaptureState.Idle)

    /** The running state. */
    val state: StateFlow<CaptureState> = mutableState.asStateFlow()

    /** Starts a capture. See [CaptureStartResult]. */
    fun start(): CaptureStartResult = synchronized(lock) {
        if (!research.on().value) return CaptureStartResult.RESEARCH_MODE_OFF
        if (mutableState.value is CaptureState.Running || slices.running.value) return CaptureStartResult.ALREADY_RUNNING
        val now = clock.wallMs()
        if (!slices.start(LOOK_BACK_MS, MAX_DURATION_MS)) return CaptureStartResult.NOT_AVAILABLE
        val running = CaptureState.Running(
            startedMs = now,
            fromMs = (now - LOOK_BACK_MS).coerceAtLeast(0L),
            endsAtMs = saturatingAdd(now, MAX_DURATION_MS),
        )
        mutableState.value = running
        showNotice(running.endsAtMs)
        CaptureStartResult.STARTED
    }

    /** Stops the running capture. It keeps what it holds. Returns false when none runs. */
    fun stop(): Boolean = synchronized(lock) { slices.stop() }

    /**
     * Watches research mode and the slice writer until cancelled: research mode off stops the
     * capture, and the end of the slice ends the running state and the notice. The recorder
     * cancels it when monitoring goes off, which also ends the slice writer, so the state goes
     * back to idle then.
     */
    override suspend fun run() {
        try {
            combine(research.on(), slices.running) { on, running -> on to running }.collect { (on, running) ->
                synchronized(lock) {
                    if (!on && running) slices.stop()
                    // Check the current value: a start can set the writer to running after this value.
                    if (!running && !slices.running.value) endLocked()
                }
            }
        } finally {
            synchronized(lock) { endLocked() }
        }
    }

    private fun endLocked() {
        if (mutableState.value !is CaptureState.Running) return
        mutableState.value = CaptureState.Idle
        hideNotice()
    }

    private fun showNotice(endsAtMs: Long) {
        try {
            notice.show(endsAtMs)
        } catch (e: RuntimeException) {
            // The capture runs also without its notice. The Research screen shows the state.
            NjLog.w(TAG, "The capture notice cannot show.", e)
        }
    }

    private fun hideNotice() {
        try {
            notice.hide()
        } catch (e: RuntimeException) {
            NjLog.w(TAG, "The capture notice cannot be removed.", e)
        }
    }

    companion object {
        /** How far back a capture starts, as far as the ring holds. */
        const val LOOK_BACK_MS: Long = QmdlSliceWriter.MAX_LOOK_BACK_MS

        /** The longest capture. */
        const val MAX_DURATION_MS: Long = QmdlSliceWriter.MAX_ON_DEMAND_MS

        private const val TAG = "OnDemandCapture"

        private fun saturatingAdd(a: Long, b: Long): Long {
            val sum = a + b
            return if (((a xor sum) and (b xor sum)) < 0) Long.MAX_VALUE else sum
        }
    }
}
