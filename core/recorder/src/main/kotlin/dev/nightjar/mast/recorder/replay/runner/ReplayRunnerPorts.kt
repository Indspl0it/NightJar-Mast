package dev.nightjar.mast.recorder.replay.runner

import android.app.Notification
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.recorder.replay.source.ReplayRange

/**
 * Runs one segment of the recording through an isolated copy of the detection and correlation
 * pipeline. The app binds it to the replay harness (the replay engine over the recorded event
 * source), with the chosen analyzer versions.
 *
 * Isolation rules for the binding. Each call builds a new pipeline instance with its own clock,
 * context, incident store and notification sink. The pipeline:
 * - never posts a notification,
 * - never changes the Status verdict,
 * - never feeds the policy engine,
 * - never writes to the incidents table.
 *
 * The same segment and the same analyzers always give the same result. A call that cannot finish
 * throws; the runner then keeps the saved progress. A cancelled call throws the cancellation.
 */
fun interface ReplayPipeline {
    /**
     * Replays the recorded events of [range] with [analyzers] (empty means every installed analyzer).
     */
    suspend fun replay(range: ReplayRange, analyzers: List<ReplayAnalyzer>): ReplaySegmentResult
}

/**
 * The `replay_runs` table and the replay findings. The app binds it to the store. Replay findings
 * go to the findings table with the run ID as their replay run, never with an incident.
 *
 * Every conditional write reads the stored state and writes in one transaction, so a cancel and a
 * segment commit never both win.
 */
interface ReplayRunStore {
    /** Inserts a new run and returns its row ID (1 or more). */
    suspend fun insert(record: ReplayRunRecord): Long

    /** The run with [id], or null when there is none. A row with an unknown state key reads as [ReplayRunState.FAILED]. */
    suspend fun get(id: Long): ReplayRunRecord?

    /** Replaces the run with the same ID when its stored state is in [expected]. */
    suspend fun replaceIf(record: ReplayRunRecord, expected: Set<ReplayRunState>): ReplayWrite

    /**
     * In one transaction: when the stored state of the run is in [expected], inserts [findings] as
     * findings of replay run `record.id` and replaces the run row with [record]. Otherwise writes
     * nothing.
     */
    suspend fun commitSegment(
        record: ReplayRunRecord,
        findings: List<Finding>,
        expected: Set<ReplayRunState>,
    ): ReplayWrite

    /** Runs in state queued or running, oldest first. */
    suspend fun unfinished(): List<ReplayRunRecord>
}

/**
 * The notification that keeps a running replay in the foreground. The app binds it, because the app
 * owns the notification channels and the text. The notification shows the progress and has a cancel
 * action that calls [ReplayWork.cancel].
 */
fun interface ReplayForegroundNotice {
    fun notification(progress: ReplayProgress): Notification
}
