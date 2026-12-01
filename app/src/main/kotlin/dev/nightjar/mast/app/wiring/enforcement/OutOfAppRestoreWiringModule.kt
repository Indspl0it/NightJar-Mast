package dev.nightjar.mast.app.wiring.enforcement

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.command.BridgeNvStore
import dev.nightjar.mast.backend.bridgeclient.command.RestoreAllResult
import dev.nightjar.mast.enforcement.restore.RestoreEverything
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import javax.inject.Provider

/**
 * Shows the restore that the bridge runs on its own when it starts (it puts back the entries of an
 * earlier run). Each such report shows in the restore result like the result of a restore
 * everything run ([RestoreEverything.showOutOfAppRestore]).
 */
@Module
@InstallIn(SingletonComponent::class)
object OutOfAppRestoreWiringModule {
    /** The name of the app-start task in logs. */
    const val TASK_NAME: String = "out_of_app_restore_report"

    @Provides
    @IntoSet
    fun outOfAppRestoreTask(
        store: Provider<BridgeNvStore>,
        restore: Provider<RestoreEverything>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = TASK_NAME
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            // Built inside the scope, off the main thread.
            scope.launch {
                OutOfAppRestoreReports(store.get().startupRestores, restore.get()::showOutOfAppRestore).run()
            }
        }
    }
}

/** Passes each restore that the bridge ran outside the app on to [show] as counts. */
class OutOfAppRestoreReports(
    private val reports: Flow<RestoreAllResult>,
    private val show: (restored: Int, failed: Int) -> Unit,
) {
    /** Runs until the flow ends or the scope ends. */
    suspend fun run() {
        reports.collect { result ->
            if (result is RestoreAllResult.Done) show(result.restored, result.failed)
        }
    }
}
