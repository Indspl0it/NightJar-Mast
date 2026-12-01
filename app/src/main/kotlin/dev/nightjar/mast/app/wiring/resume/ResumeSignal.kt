package dev.nightjar.mast.app.wiring.resume

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * The events after which a stream that failed or ended can work again: the app comes to the
 * foreground, the user unlocks the phone, the bridge session comes up. A source calls [fire] for
 * each such event.
 *
 * It holds a count, not a pulse. A reader notes the count before a try and waits for a larger
 * count after the try fails, so an event that comes between the failure and the wait is not lost.
 * Nothing in here has a timer.
 */
class ResumeSignal {
    private val count = MutableStateFlow(0L)

    /** The number of events so far. */
    val generation: StateFlow<Long> = count.asStateFlow()

    /** Records one event that can change the outcome of a failed try. */
    fun fire() {
        count.update { it + 1L }
    }

    /** Waits until the count is larger than [seen]. */
    suspend fun awaitAfter(seen: Long) {
        count.first { it > seen }
    }

    /**
     * Runs [attempt] now. When it returns or fails, waits for the next event, then runs it again.
     * Never returns; a cancel of the caller ends it. [onFailure] gets each failure that is not a
     * cancel, so the caller can log or count it before the wait.
     */
    suspend fun runOnEachEvent(
        onFailure: (Exception) -> Unit = {},
        attempt: suspend () -> Unit,
    ): Nothing {
        while (true) {
            val seen = count.value
            try {
                attempt()
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                onFailure(e)
            }
            awaitAfter(seen)
        }
    }
}
