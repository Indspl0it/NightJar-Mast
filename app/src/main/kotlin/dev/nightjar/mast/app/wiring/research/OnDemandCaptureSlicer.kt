package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.recorder.slice.SliceKeys
import dev.nightjar.mast.recorder.slice.SliceRow
import dev.nightjar.mast.research.livelog.data.CaptureSlicer
import dev.nightjar.mast.research.livelog.data.SliceFailure
import dev.nightjar.mast.research.livelog.data.SliceResult
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "Save last N minutes" of the live console, through the QMDL slice writer of the recorder.
 *
 * - It starts an on-demand slice that looks back [minutes][saveLast] (1 to [MAX_MINUTES]) and
 *   ends at once. The writer reads that window from the bridge raw data ring into an encrypted
 *   slice file and lists it in raw_slices.
 * - It waits until the writer is done, at most [timeoutMs], then reads the new on-demand row:
 *   - complete with bytes: [SliceResult.Saved] with the file name.
 *   - failed with no new bridge, file or store failure: the ring had nothing in the window, [SliceResult.Empty].
 *   - anything else: [SliceResult.Failed] with the [SliceFailure] that names the cause.
 * - It gives [SliceResult.Failed] when the writer does not start the slice: the recorder does not
 *   run, the raw modem log is not available, or another on-demand slice runs.
 * - One call at a time; a second call waits for the first.
 *
 * It only reads the bridge ring. It never writes to the modem.
 *
 * @param start starts the on-demand slice with this look-back in ms. False when it did not start.
 * @param running true while the on-demand slice is written.
 * @param bridgeFailures the count of failed bridge requests of the writer so far.
 * @param onDemandSlices the on-demand rows of raw_slices.
 * @param fileFailures the count of slice files that the writer could not create, write or close so far.
 * @param storeFailures the count of failed store calls of the writer so far.
 * @param whyNotStarted the reason that [start] returned false. It goes to the log and to the message.
 * @param log writes one line for each failed save, with its cause.
 */
class OnDemandCaptureSlicer(
    private val start: (lookBackMs: Long) -> Boolean,
    private val running: StateFlow<Boolean>,
    private val bridgeFailures: () -> Long,
    private val onDemandSlices: suspend () -> List<SliceRow>,
    private val timeoutMs: Long = TIMEOUT_MS,
    private val whyNotStarted: () -> SliceFailure = { SliceFailure.NOT_STARTED },
    private val fileFailures: () -> Long = { 0L },
    private val storeFailures: () -> Long = { 0L },
    private val log: (String) -> Unit = { NjLog.w(TAG, it) },
) : CaptureSlicer {
    private val mutex = Mutex()

    override suspend fun saveLast(minutes: Int): SliceResult = mutex.withLock {
        val lookBackMs = minutes.coerceIn(1, MAX_MINUTES).toLong() * MS_PER_MINUTE
        val before = onDemandSlices().mapTo(HashSet()) { it.id }
        val failuresBefore = bridgeFailures()
        val filesBefore = fileFailures()
        val storeBefore = storeFailures()
        if (!start(lookBackMs)) {
            val reason = whyNotStarted()
            return@withLock failed(reason, "the slice did not start (${reason.name.lowercase()})")
        }
        withTimeoutOrNull(timeoutMs) { running.first { !it } }
            ?: return@withLock failed(SliceFailure.TIMEOUT, "the slice writer did not finish in $timeoutMs ms")
        val row = onDemandSlices().filter { it.id !in before }.maxByOrNull { it.id }
            ?: return@withLock if (storeFailures() != storeBefore) {
                failed(SliceFailure.STORE, "the writer could not store the slice row")
            } else {
                failed(SliceFailure.NO_SLICE, "the writer finished but listed no new on-demand slice")
            }
        when {
            row.state == SliceKeys.STATE_COMPLETE && row.sizeBytes > 0L -> SliceResult.Saved(row.fileName)
            row.state == SliceKeys.STATE_FAILED -> when {
                bridgeFailures() != failuresBefore -> failed(SliceFailure.BRIDGE, "the bridge failed to give the raw data")
                fileFailures() != filesBefore -> failed(SliceFailure.FILE, "the slice file could not be written")
                storeFailures() != storeBefore -> failed(SliceFailure.STORE, "the slice row could not be stored")
                else -> SliceResult.Empty
            }
            else -> failed(SliceFailure.UNKNOWN, "the slice ended in state ${row.state} with ${row.sizeBytes} bytes")
        }
    }

    private fun failed(reason: SliceFailure, cause: String): SliceResult {
        log("Save last minutes failed: $cause.")
        return SliceResult.Failed(reason)
    }

    companion object {
        private const val TAG = "NightJarResearch"

        /** The longest look-back. The writer keeps at most 30 minutes. */
        const val MAX_MINUTES: Int = 30

        /** How long a save may take before it counts as failed. */
        const val TIMEOUT_MS: Long = 120_000L

        private const val MS_PER_MINUTE: Long = 60_000L
    }
}
