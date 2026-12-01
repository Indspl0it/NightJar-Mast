package dev.nightjar.mast.detection.runtime.checkpoint

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The states of every lane now. The scheduler implements it: it reads each lane's states on that
 * lane's own thread, so a snapshot never races a step.
 */
fun interface LaneSnapshotSource {
    /** One snapshot per open lane. */
    suspend fun snapshot(): Collection<LaneSnapshot>

    /**
     * Emits when a lane saw a change of the serving cell, the network type or the registration.
     * [CheckpointLoop] saves at once after a change. The default never emits, so only the save at
     * the stop runs.
     */
    val changes: Flow<Unit>
        get() = emptyFlow()
}

/**
 * Saves a checkpoint when a lane reports a change of the serving cell, the network type or the
 * registration, and one more when it stops, for example when the service stops and cancels its
 * scope. There is no timer: marks that come during a save join into one mark, so many changes go
 * into one save. While nothing changes, nothing runs.
 *
 * The last save runs even though the coroutine is cancelled, but it is bounded by [stopSaveTimeoutMs]
 * so a stuck store cannot hold the service stop. A snapshot or a save that throws is counted by the
 * checkpointer or skipped here, and the loop goes on: checkpointing never stops detection.
 */
class CheckpointLoop(
    private val checkpointer: AnalyzerCheckpointer,
    private val source: LaneSnapshotSource,
    private val stopSaveTimeoutMs: Long = DEFAULT_STOP_SAVE_TIMEOUT_MS,
) {
    init {
        require(stopSaveTimeoutMs > 0) { "The stop save timeout must be positive: $stopSaveTimeoutMs" }
    }

    /** Runs until cancelled. Call it from the scope of the detection service. */
    suspend fun run() {
        try {
            coroutineScope {
                val changed = Channel<Unit>(Channel.CONFLATED)
                launch { source.changes.collect { changed.trySend(Unit) } }
                while (true) {
                    changed.receive()
                    saveOnce()
                }
            }
        } finally {
            withContext(NonCancellable) {
                withTimeoutOrNull(stopSaveTimeoutMs) { saveOnce() }
            }
        }
    }

    /** Takes one snapshot and saves it. Returns null when the snapshot failed. */
    suspend fun saveOnce(): SaveResult? {
        val snapshots = try {
            source.snapshot()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        return checkpointer.save(snapshots)
    }

    companion object {
        /** The longest wait for the save when the loop stops: 2 s. */
        const val DEFAULT_STOP_SAVE_TIMEOUT_MS: Long = 2_000L
    }
}
