package dev.nightjar.mast.replay.rescore

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.replay.engine.ReplaySource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Re-scores a time range for a caller that has no user to accept a plan: the database recovery,
 * after it rebuilt the events from the bridge ring.
 *
 * - A range that is not valid (before 0, or its end before its start) is ignored.
 * - Re-scores run one after the other. Two at once would plan against the same live incidents and
 *   add the same incident twice.
 * - The replay runs on [dispatcher], never on the caller's thread.
 * - A failure (an unreadable source, an engine that does not settle) is thrown, before anything
 *   is written, so the caller can report that the re-check did not run.
 * - The outcome is logged in counts only: changed, added, left as they were, missing, and changes
 *   that the re-score log did not take.
 *
 * @param newRescorer makes a re-scorer with new analyzer instances, so no state of the live
 *   pipeline passes to the replay.
 * @param sourceFor the stored events of a range.
 */
class RescoreRunner(
    private val newRescorer: () -> Rescorer,
    private val sourceFor: (fromMs: Long, toMs: Long) -> ReplaySource,
    private val dispatcher: CoroutineDispatcher,
) {
    private val serial = Mutex()

    /** Re-scores the range. Returns null when the range is not valid and nothing ran. */
    suspend fun run(fromMs: Long, toMs: Long): AcceptResult? {
        if (fromMs < 0L || toMs < fromMs) return null
        return serial.withLock {
            withContext(dispatcher) {
                val result = newRescorer().rescoreNow(RescoreRequest(fromMs, toMs), sourceFor(fromMs, toMs))
                NjLog.i(
                    TAG,
                    "rescore: ${result.updated.size} changed, ${result.added.size} added, " +
                        "${result.conflicts.size} left as they were, ${result.missing.size} missing",
                )
                if (result.notLogged.isNotEmpty()) {
                    NjLog.w(TAG, "rescore: ${result.notLogged.size} changes were not recorded in the re-score log")
                }
                result
            }
        }
    }

    private companion object {
        const val TAG = "RescoreRunner"
    }
}
