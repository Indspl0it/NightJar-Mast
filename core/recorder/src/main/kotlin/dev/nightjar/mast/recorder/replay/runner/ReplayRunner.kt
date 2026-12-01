package dev.nightjar.mast.recorder.replay.runner

import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.replay.source.RecordedEventReader
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException

/**
 * Runs a replay of recorded events in segments and saves each finished segment, so a run continues
 * after process death from its last saved segment.
 *
 * The runner writes only through [store]: the `replay_runs` row and the findings of the replay run.
 * The [pipeline] is an isolated instance (see [ReplayPipeline]), so a replay never posts a
 * notification, never changes the Status verdict, never feeds the policy engine and never writes
 * to the incidents table.
 *
 * States: [start] makes a queued run. [run] moves it to running, then to complete, failed or
 * cancelled. [cancel] works in any unfinished state. A finished run never runs again.
 */
class ReplayRunner(
    private val store: ReplayRunStore,
    private val pipeline: ReplayPipeline,
    private val reader: RecordedEventReader,
    private val clock: Clock,
) {
    /**
     * Saves a queued run for [request] and returns its ID. The end of the range is cut to now, so
     * events that come in while the replay runs never change its segments.
     */
    suspend fun start(request: ReplayRequest): Long {
        val now = clock.wallMs().coerceAtLeast(0L)
        val to = minOf(request.range.toMs, now)
        val from = minOf(request.range.fromMs, to)
        val range = ReplayRange(from, to, request.range.sims)
        val checkpoint = ReplayCheckpoint(range, request.analyzers)
        val id = store.insert(
            ReplayRunRecord(
                createdMs = now,
                sourceRef = sourceRef(range),
                analyzers = ReplaySummary.analyzersJson(request.analyzers),
                state = ReplayRunState.QUEUED,
                checkpoint = checkpoint.encode(),
            ),
        )
        check(id > 0) { "The store gave no row ID for the new replay run." }
        return id
    }

    /**
     * Runs the unsaved segments of run [runId].
     *
     * - A finished run returns its outcome and does nothing.
     * - Each segment is replayed, then saved with its findings in one transaction. Before each
     *   segment the progress goes to [onProgress], and once more at the end.
     * - A segment that throws keeps the saved progress and leaves the run unfinished: the result is
     *   [ReplayOutcome.RETRY]. There is no retry timer and no attempt count. The app starts the
     *   unfinished runs again at its next start ([unfinished]), or the user starts the run again,
     *   and it continues from the saved segment.
     * - A cancel during a segment wins: the segment is not saved and the result is cancelled.
     * - Cancellation of the calling coroutine (the system stops the job) goes up unchanged and the
     *   run stays running, so the next start continues it.
     */
    suspend fun run(runId: Long, onProgress: suspend (ReplayProgress) -> Unit = {}): ReplayOutcome {
        var record = store.get(runId) ?: return ReplayOutcome.MISSING
        finishedOutcome(record.state)?.let { return it }

        var checkpoint = record.checkpoint?.let(ReplayCheckpoint::decode)
            ?: return fail(record, ReplaySummary(), 0, "The saved progress of this replay cannot be read.")

        try {
            if (checkpoint.boundaries == null) {
                val range = checkpoint.range
                val boots = reader.boots(range.fromMs, range.toMs, range.sims)
                checkpoint = checkpoint.copy(boundaries = ReplayCheckpoint.plan(range, boots))
            }
            val running = record.copy(state = ReplayRunState.RUNNING, checkpoint = checkpoint.encode())
            when (val write = store.replaceIf(running, UNFINISHED)) {
                ReplayWrite.Done -> record = running
                ReplayWrite.Missing -> return ReplayOutcome.MISSING
                is ReplayWrite.Conflict -> return finishedOutcome(write.state) ?: ReplayOutcome.RETRY
            }

            val total = checkpoint.segmentCount
            while (checkpoint.nextSegment < total) {
                currentCoroutineContext().ensureActive()
                val index = checkpoint.nextSegment
                onProgress(progress(runId, checkpoint))
                val segment = checkpoint.segment(index)
                val result = if (segment.fromMs == segment.toMs) EMPTY else pipeline.replay(segment, checkpoint.analyzers)
                val next = checkpoint.copy(nextSegment = index + 1, summary = checkpoint.summary.plus(result))
                val last = next.nextSegment == total
                val updated = record.copy(
                    state = if (last) ReplayRunState.COMPLETE else ReplayRunState.RUNNING,
                    checkpoint = next.encode(),
                    summary = next.summary.toJson(total),
                    finishedMs = if (last) clock.wallMs() else null,
                )
                when (val write = store.commitSegment(updated, result.findings, RUNNING_ONLY)) {
                    ReplayWrite.Done -> {
                        record = updated
                        checkpoint = next
                    }
                    ReplayWrite.Missing -> return ReplayOutcome.MISSING
                    is ReplayWrite.Conflict -> return finishedOutcome(write.state) ?: ReplayOutcome.RETRY
                }
            }
            onProgress(progress(runId, checkpoint))
            return ReplayOutcome.COMPLETE
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ReplayOutcome.RETRY
        }
    }

    /**
     * Cancels run [runId] when it is queued or running. Segments saved before stay with the run.
     * The caller also stops the job ([ReplayWork.cancel] does both).
     */
    suspend fun cancel(runId: Long): ReplayCancel {
        // A segment commit can change the row between the read and the write; then read again.
        repeat(CANCEL_TRIES) {
            val record = store.get(runId) ?: return ReplayCancel.MISSING
            if (record.state.finished) return ReplayCancel.ALREADY_FINISHED
            val cancelled = record.copy(state = ReplayRunState.CANCELLED, finishedMs = clock.wallMs())
            when (val write = store.replaceIf(cancelled, setOf(record.state))) {
                ReplayWrite.Done -> return ReplayCancel.CANCELLED
                ReplayWrite.Missing -> return ReplayCancel.MISSING
                is ReplayWrite.Conflict -> if (write.state.finished) return ReplayCancel.ALREADY_FINISHED
            }
        }
        // The state stays unfinished and keeps changing: it is queued or running, so a last
        // write that accepts both settles it.
        val record = store.get(runId) ?: return ReplayCancel.MISSING
        val cancelled = record.copy(state = ReplayRunState.CANCELLED, finishedMs = clock.wallMs())
        return when (store.replaceIf(cancelled, UNFINISHED)) {
            ReplayWrite.Done -> ReplayCancel.CANCELLED
            ReplayWrite.Missing -> ReplayCancel.MISSING
            is ReplayWrite.Conflict -> ReplayCancel.ALREADY_FINISHED
        }
    }

    /** The runs that are queued or running, so the app can start their jobs again. */
    suspend fun unfinished(): List<Long> = store.unfinished().filter { !it.state.finished }.map { it.id }

    private suspend fun fail(record: ReplayRunRecord, summary: ReplaySummary, total: Int, reason: String): ReplayOutcome {
        val failed = record.copy(
            state = ReplayRunState.FAILED,
            summary = summary.toJson(total, error = reason),
            finishedMs = clock.wallMs(),
        )
        return when (val write = store.replaceIf(failed, UNFINISHED)) {
            ReplayWrite.Done -> ReplayOutcome.FAILED
            ReplayWrite.Missing -> ReplayOutcome.MISSING
            is ReplayWrite.Conflict -> finishedOutcome(write.state) ?: ReplayOutcome.FAILED
        }
    }

    private fun progress(runId: Long, checkpoint: ReplayCheckpoint): ReplayProgress {
        val limits = checkpoint.boundaries.orEmpty()
        return ReplayProgress(
            runId = runId,
            segmentsDone = checkpoint.nextSegment,
            segmentsTotal = checkpoint.segmentCount,
            eventsReplayed = checkpoint.summary.eventsReplayed,
            positionMs = limits.getOrNull(checkpoint.nextSegment) ?: checkpoint.range.fromMs,
        )
    }

    companion object {
        private const val CANCEL_TRIES = 3

        private val UNFINISHED = setOf(ReplayRunState.QUEUED, ReplayRunState.RUNNING)
        private val RUNNING_ONLY = setOf(ReplayRunState.RUNNING)

        private val EMPTY = ReplaySegmentResult(
            findings = emptyList(),
            incidents = emptyList(),
            analyzers = emptyList(),
            eventsRead = 0,
            eventsReplayed = 0,
            eventsUndecodable = 0,
        )

        /** The outcome of a finished state, or null while the run is not finished. */
        private fun finishedOutcome(state: ReplayRunState): ReplayOutcome? = when (state) {
            ReplayRunState.COMPLETE -> ReplayOutcome.COMPLETE
            ReplayRunState.CANCELLED -> ReplayOutcome.CANCELLED
            ReplayRunState.FAILED -> ReplayOutcome.FAILED
            ReplayRunState.QUEUED, ReplayRunState.RUNNING -> null
        }

        /** The range as plain text: `from-to` in wall-clock milliseconds, then the SIM slots, if any. */
        internal fun sourceRef(range: ReplayRange): String {
            val sims = if (range.sims.isEmpty()) "all" else range.sims.sorted().joinToString(",")
            return "${range.fromMs}-${range.toMs};sims=$sims"
        }
    }
}
