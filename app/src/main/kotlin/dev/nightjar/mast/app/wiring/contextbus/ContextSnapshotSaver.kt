package dev.nightjar.mast.app.wiring.contextbus

import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.ContextSnapshotStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Saves the context records of all SIMs when they change and when the app leaves the foreground,
 * so a restarted process gets the context back. A snapshot is used only while it is at most
 * [dev.nightjar.mast.context.state.ContextTiming.SNAPSHOT_MAX_AGE_MS] old. The save at each stop
 * of the app makes the snapshot new again, also when the records did not change.
 *
 * - A change of any record starts a save of all SIMs. Changes that come in while a save runs
 *   are merged into one next save. No timer runs.
 * - A value of [stops] saves at once.
 *
 * The snapshots never hold the home network. A failed save is counted; the next change or the
 * next stop saves again.
 *
 * @param records the records to save.
 * @param store where the snapshots go.
 * @param wallMs the wall clock in milliseconds.
 * @param elapsedNs the elapsed real-time clock in nanoseconds, the clock of the event times.
 * @param stops one value each time the app leaves the foreground.
 */
internal class ContextSnapshotSaver(
    private val records: ContextRecords,
    private val store: ContextSnapshotStore,
    private val wallMs: () -> Long,
    private val elapsedNs: () -> Long,
    private val stops: Flow<Unit> = emptyFlow(),
) {
    private val failed = AtomicLong()

    /** Saves that threw. */
    val failedSaves: Long get() = failed.get()

    /** Saves on each change and each stop until the calling coroutine is cancelled. */
    suspend fun run() = coroutineScope {
        launch { stops.collect { saveNow() } }
        val changes = merge(*records.slots.mapNotNull { records.record(it) }.map { flow -> flow.drop(1).map { } }.toTypedArray())
        changes.conflate().collect { saveNow() }
    }

    /** Saves one snapshot for each SIM now. */
    suspend fun saveNow() {
        for (snapshot in records.snapshots(wallMs(), elapsedNs())) {
            try {
                store.save(snapshot)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed.incrementAndGet()
            }
        }
    }
}
