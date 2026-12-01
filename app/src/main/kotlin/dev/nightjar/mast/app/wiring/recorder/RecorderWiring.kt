package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.app.wiring.bringup.appStops
import dev.nightjar.mast.recorder.health.ModemHealthRecorder
import dev.nightjar.mast.recorder.runtime.RecorderController
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.DroppedInterval
import dev.nightjar.mast.store.api.EventDao
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Starts the recorder and the jobs that join it to the store.
 *
 * - The recorder controller, which runs every recorder component while monitoring is on.
 * - The `sims` table follower, so the writer ports can fill `sim_id`.
 * - The drops of the batching writer go to [ModemHealthRecorder.onWriterOverflow], which records
 *   them as a `writer_overflow` monitoring gap. Every priority class counts.
 * - The Keep history settings follower, for the recorder retention rules.
 *
 * The recorder app-start task calls [start] once, with the app-start scope (see
 * [RecorderStartModule]). A second call does nothing.
 */
@Singleton
class RecorderWiring @Inject constructor(
    private val controller: RecorderController,
    private val health: ModemHealthRecorder,
    private val writer: BatchingWriter,
    private val sims: SimIdTable,
    private val eventDao: EventDao,
    private val keepHistory: KeepHistoryChoice,
    private val preferences: PreferenceStore,
    private val clock: Clock,
) {
    private val started = AtomicBoolean(false)

    /** Starts everything in [scope], or in a new process-long scope. Returns false when already started. */
    fun start(scope: CoroutineScope = processScope()): Boolean {
        if (!started.compareAndSet(false, true)) return false
        scope.launch { sims.follow(eventDao, clock::wallMs) }
        scope.launch { keepHistory.follow(preferences) }
        scope.launch { forwardDrops(writer.drops, health::onWriterOverflow) }
        // The rates and gaps counted so far are written when the app leaves the foreground.
        scope.launch { appStops().collect { health.flush() } }
        controller.start(scope)
        return true
    }

    internal companion object {
        private const val TAG = "NightJarRecorder"

        /** Reports each dropped interval of the writer, of any priority class, as a writer overflow. */
        suspend fun forwardDrops(drops: Flow<DroppedInterval>, onOverflow: (fromMs: Long, toMs: Long) -> Unit) {
            drops.collect { onOverflow(it.fromMs, it.toMs) }
        }

        /** A process-long scope. A failed job is logged and never cancels the other jobs. */
        fun processScope(): CoroutineScope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
                NjLog.e(TAG, "A recorder wiring job failed.", error)
            },
        )
    }
}
