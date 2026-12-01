package dev.nightjar.mast.enforcement.snapshot

import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Takes the first-launch stock snapshot through the bridge, and one more snapshot for each SIM.
 *
 * The bridge owns the record. This class supplies the values that only the app can read. A change
 * never waits for a snapshot: [beforeChange] starts the snapshot of the scope of the change (the
 * global scope, and the SIM of the change) in [scope] and returns at once, and the change runs. It
 * says whether the snapshot was already answered, so the caller can report a change that ran before
 * its snapshot finished. A run has one deadline of [deadlineMs].
 *
 * Every run starts from a real event and is tried once per event: the bridge came up
 * ([onBridgeUp]), a SIM was added or swapped ([onSimChanged]), or a change is about to run
 * ([beforeChange]). A run that did not get an answer waits for the next event. There is no timer
 * and no retry loop.
 *
 * - After an app data clear the snapshot is still on the bridge. [onBridgeUp] asks for the status
 *   first and starts no new global snapshot when one exists.
 * - A snapshot with a newer schema is never started again: the bridge reads nothing from it.
 */
class StockSnapshotCoordinator(
    private val port: StockSnapshotPort,
    private val sources: () -> Set<FrameworkStockSource>,
    private val serials: SimSerialSource,
    private val log: EnforcementLog,
    private val scope: CoroutineScope,
    private val deadlineMs: Long = SNAPSHOT_DEADLINE_MS,
) : StockCaptureGate {
    private val mutex = Mutex()
    private val done: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private val running = HashMap<Int, CompletableDeferred<Boolean>>()
    private val reportFlow = MutableStateFlow<SnapshotReport?>(null)

    // False from a bridge session end until the next session reaches the up state. The trigger
    // reports the state at once at start, so the first value comes before any change.
    @Volatile
    private var bridgeUp = true

    /** The newest state that the bridge reported, or null before the first answer. */
    val report: StateFlow<SnapshotReport?> = reportFlow.asStateFlow()

    /**
     * The bridge is connected. Asks for the status, starts the global snapshot when the bridge has
     * none (or when some items are still unknown, or the snapshot is damaged), then takes the
     * snapshot of each SIM that is in the phone. It never throws except for a cancellation.
     */
    suspend fun onBridgeUp() {
        bridgeUp = true
        val answered = withTimeoutOrNull(deadlineMs) { port.status() }
        val report = (answered as? SnapshotAnswer.Reported)?.report
        if (report == null) {
            log.warn("Stock snapshot: the status was not answered. The next connection asks again.")
            return
        }
        reportFlow.value = report
        when (report.state) {
            SnapshotState.NONE, SnapshotState.DAMAGED -> capture(GLOBAL, null)
            SnapshotState.SEALED_PARTIAL -> capture(GLOBAL, report.unknownKeys)
            SnapshotState.SEALED, SnapshotState.NEWER_SCHEMA -> markDone(GLOBAL)
        }
        for (slot in serials.presentSlots()) capture(slot, null)
    }

    /** The bridge session ended. [beforeChange] starts no capture until the next session. */
    fun onBridgeDown() {
        bridgeUp = false
    }

    /** A SIM showed up in [slot]. It gets its snapshot when it has none yet in this process. */
    suspend fun onSimAdded(slot: Int) {
        if (slot >= 0) capture(slot, null)
    }

    /** The card in [slot] was swapped for another. The old section of the slot does not count any more. */
    suspend fun onSimChanged(slot: Int) {
        if (slot < 0) return
        mutex.withLock { done.remove(slot) }
        capture(slot, null)
    }

    /** Asks the bridge for its status and keeps the answer. It never starts a snapshot. */
    suspend fun refresh(): SnapshotReport? {
        val answered = withTimeoutOrNull(deadlineMs) { port.status() }
        val report = (answered as? SnapshotAnswer.Reported)?.report ?: return reportFlow.value
        reportFlow.value = report
        return report
    }

    override fun beforeChange(slot: Int?): Boolean {
        // With the bridge down, nothing is started. The change goes on and the caller reports
        // "old value not saved". The next bridge session takes the snapshot.
        if (!bridgeUp) return false
        val pending = listOfNotNull(GLOBAL, slot?.takeIf { it >= 0 }).filter { it !in done }
        for (scopeSlot in pending) scope.launch { capture(scopeSlot, null) }
        return pending.isEmpty()
    }

    private fun markDone(scopeSlot: Int) {
        done += scopeSlot
    }

    /**
     * Runs the snapshot of one scope once and waits for its answer, or waits for the run that
     * already started. [only] limits the items to those that are still unknown. True when the scope
     * is answered.
     */
    private suspend fun capture(scopeSlot: Int, only: Set<String>?): Boolean {
        var mine: CompletableDeferred<Boolean>? = null
        val other = mutex.withLock {
            if (scopeSlot in done) return true
            running[scopeSlot] ?: CompletableDeferred<Boolean>().also {
                running[scopeSlot] = it
                mine = it
            }
        }
        val own = mine ?: return withTimeoutOrNull(deadlineMs) { other.await() } ?: false
        var answered = false
        try {
            answered = run(scopeSlot, only)
        } finally {
            mutex.withLock {
                running.remove(scopeSlot)
                if (answered) done += scopeSlot
            }
            own.complete(answered)
        }
        return answered
    }

    private suspend fun run(scopeSlot: Int, only: Set<String>?): Boolean {
        val scope = if (scopeSlot == GLOBAL) SnapshotScope.GLOBAL else SnapshotScope.SIM
        val items = ArrayList<StockItem>()
        for (source in sources()) {
            try {
                items += source.read(scope, scopeSlot, only)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                log.warn("Stock snapshot: a source could not read its items.", e)
            }
        }
        val digits = if (scope == SnapshotScope.SIM) serials.serialDigits(scopeSlot) else null
        try {
            val answer = withTimeoutOrNull(deadlineMs) { port.begin(scope, scopeSlot, items, digits) }
            return when (answer) {
                is SnapshotAnswer.Reported -> {
                    reportFlow.value = answer.report
                    true
                }
                is SnapshotAnswer.Failed -> {
                    log.warn("Stock snapshot: the bridge did not take the snapshot (${answer.reason}).")
                    false
                }
                null -> {
                    log.warn("Stock snapshot: no answer in time. The change goes on with its own prior.")
                    false
                }
            }
        } finally {
            // The serial number lives only as long as this one request.
            digits?.fill(0)
        }
    }

    companion object {
        /** The slot value of the global scope. */
        const val GLOBAL: Int = -1

        /** The deadline of one snapshot run, as in the design. Items not read by then are unknown. */
        const val SNAPSHOT_DEADLINE_MS: Long = 60_000L
    }
}
