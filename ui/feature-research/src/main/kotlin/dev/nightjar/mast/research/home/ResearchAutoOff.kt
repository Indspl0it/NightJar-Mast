package dev.nightjar.mast.research.home

import android.os.SystemClock
import dev.nightjar.mast.core.api.service.platform.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Optional
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Turns research mode off [IDLE_MILLIS] after the last Research interaction.
 *
 * There is one deadline. Research mode turning on sets it, and each [touch] moves it to
 * [IDLE_MILLIS] after now. One wait runs toward the deadline: a new deadline replaces the wait, so
 * a second timer never exists. When the deadline passes, the wait turns research mode off once.
 * When research mode goes off for another reason, the deadline is gone and nothing waits.
 *
 * The deadline uses the elapsed clock, so a change of the wall clock cannot make it shorter or
 * longer. The elapsed clock also runs while the phone sleeps. The wait checks it after each sleep
 * of the coroutine timer, so a deep sleep cannot keep research mode on for longer.
 *
 * Call [start] once when the app starts. Research mode that is already on at process start counts
 * as an interaction, because nothing else says when the user last used a tool.
 */
@Singleton
class ResearchAutoOff @Inject constructor(
    private val mode: ResearchModeStore,
    clock: Optional<Clock>,
    @ResearchIo dispatcher: CoroutineDispatcher,
) {
    private val elapsedNs: () -> Long =
        if (clock.isPresent) clock.get()::elapsedNs else SystemClock::elapsedRealtimeNanos
    private val wallMs: () -> Long =
        if (clock.isPresent) clock.get()::wallMs else System::currentTimeMillis
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val started = AtomicBoolean(false)

    // The elapsed time in nanoseconds when research mode turns off, or null while it is off.
    private val deadlineNs = MutableStateFlow<Long?>(null)

    /** Starts to follow research mode. Calling it again does nothing. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            mode.enabled.collect { on -> deadlineNs.value = if (on) nextDeadline() else null }
        }
        scope.launch {
            // A new deadline cancels the wait for the old one.
            deadlineNs.collectLatest { deadline ->
                if (deadline != null) {
                    waitUntil(deadline)
                    turnOff()
                }
            }
        }
    }

    /**
     * The wall-clock time at which research mode turns off, or null while it is off. It emits again
     * when a Research interaction moves the deadline. The time is the deadline seen on the wall clock
     * at the moment of the change, so the Research screens can show "turns off at 14:22" without a timer.
     */
    fun turnsOffAtWallMs(): Flow<Long?> = deadlineNs.map { deadline ->
        if (deadline == null) {
            null
        } else {
            val leftMs = (deadline - elapsedNs()) / NANOS_PER_MILLI
            if (wallMs() > Long.MAX_VALUE - leftMs) Long.MAX_VALUE else wallMs() + leftMs
        }
    }

    /** Records a Research interaction: the deadline moves to [IDLE_MILLIS] from now. Does nothing while the mode is off. */
    fun touch() {
        deadlineNs.update { if (it == null) null else nextDeadline() }
    }

    private fun nextDeadline(): Long {
        val now = elapsedNs()
        return if (now > Long.MAX_VALUE - IDLE_NS) Long.MAX_VALUE else now + IDLE_NS
    }

    private suspend fun waitUntil(deadline: Long) {
        while (true) {
            val left = deadline - elapsedNs()
            if (left <= 0L) return
            delay((left / NANOS_PER_MILLI).coerceAtLeast(1L))
        }
    }

    private suspend fun turnOff() {
        try {
            mode.setEnabled(false)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The store could not save the choice. The next interaction or the next start sets a new
            // deadline. Nothing tries again on a timer.
        }
    }

    companion object {
        /** Research mode turns off after 20 minutes without a Research interaction. */
        const val IDLE_MILLIS: Long = 20L * 60 * 1_000

        private const val NANOS_PER_MILLI = 1_000_000L
        private const val IDLE_NS = IDLE_MILLIS * NANOS_PER_MILLI
    }
}
