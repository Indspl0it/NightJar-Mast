package dev.nightjar.mast.app.wiring.store

import android.content.Context
import androidx.work.WorkManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.app.wiring.startup.StartupLog
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.store.recovery.StoreRecovery
import dev.nightjar.mast.store.recovery.StoreRecoveryWatcher
import dev.nightjar.mast.store.retention.RetentionWorker
import dev.nightjar.mast.store.wipe.SecureWiper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import javax.inject.Provider

/**
 * Starts the store parts that were bound but never started: the database recovery (a deferred
 * recovery, then the watcher), the resume of an interrupted wipe, and the daily retention run.
 */
@Module
@InstallIn(SingletonComponent::class)
object StoreStartModule {
    private const val TAG = "NightJarStore"

    private val LOG = StartupLog { step, error -> NjLog.e(TAG, "Store start step $step failed.", error) }

    @Provides
    @IntoSet
    fun storeStartTask(
        recovery: Provider<StoreRecovery>,
        wiper: Provider<SecureWiper>,
        watcher: Provider<StoreRecoveryWatcher>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = StoreStartTask(
        recoverPending = { recovery.get().recoverPending() },
        resumeWipe = { wiper.get().resumeInterrupted() },
        startWatcher = { watcher.get().start(scope, runPending = false) },
        log = LOG,
    )

    @Provides
    @IntoSet
    fun retentionScheduleTask(@ApplicationContext context: Context): AppStartTask =
        RetentionScheduleTask { RetentionWorker.schedule(WorkManager.getInstance(context)) }
}

/**
 * Queues the daily retention run at each start. The work is unique with KEEP, so a start never
 * adds a second copy. A queue call that throws fails this task only; the next start tries again.
 */
internal class RetentionScheduleTask(private val schedule: () -> Unit) : AppStartTask {
    override val name: String = "retention_schedule"
    override val order: Int = AppStartOrder.DEFAULT

    override fun start() = schedule()
}

/**
 * The store start task. It runs on the start-up background thread, before every task that uses
 * the database, and blocks that thread until its first two steps end:
 * 1. A recovery that an earlier process deferred. The database provider moved the corrupt file
 *    aside before the database was built, so this step works even when a reader (for example a
 *    deep link) opened the fresh database first. A reader that runs the same step at the same time
 *    waits for this one and then finds nothing left to do.
 * 2. The resume of a wipe that a process stop interrupted.
 * 3. The recovery watcher, without a second pending run.
 * A step that throws is logged and the next step still runs. The watcher always starts.
 */
internal class StoreStartTask(
    private val recoverPending: suspend () -> Any?,
    private val resumeWipe: suspend () -> Any?,
    private val startWatcher: () -> Unit,
    private val log: StartupLog,
) : AppStartTask {
    override val name: String = "store_start"
    override val order: Int = AppStartOrder.STORE

    override fun start() {
        runBlocking {
            step(PENDING_RECOVERY) { recoverPending() }
            step(WIPE_RESUME) { resumeWipe() }
        }
        try {
            startWatcher()
        } catch (e: RuntimeException) {
            log.failed(WATCHER, e)
        }
    }

    private suspend fun step(name: String, block: suspend () -> Any?) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.failed(name, e)
        }
    }

    companion object {
        const val PENDING_RECOVERY: String = "store_pending_recovery"
        const val WIPE_RESUME: String = "store_wipe_resume"
        const val WATCHER: String = "store_recovery_watcher"
    }
}
