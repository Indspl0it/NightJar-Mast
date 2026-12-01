package dev.nightjar.mast.app.wiring.bridge.research

import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.research.home.ResearchModeStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Provider

/**
 * Starts the research-mode push to the bridge at app start ([ResearchModePusher]). The push runs
 * for the life of the process on the app-start scope.
 */
@Module
@InstallIn(SingletonComponent::class)
object ResearchModeWiringModule {
    /** The name of the app-start task in logs. */
    const val TASK_NAME: String = "research_mode_push"

    @Provides
    @IntoSet
    fun researchModePushTask(
        client: Provider<BridgeClient>,
        requests: Provider<BridgeRequests>,
        store: Provider<ResearchModeStore>,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = TASK_NAME
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            // Built inside the scope, off the main thread, so no part that the first build makes
            // (the bridge client, the research store) can touch the disk on the main thread.
            scope.launch {
                val pusher = ResearchModePusher(
                    health = client.get().health,
                    enabled = store.get().enabled,
                    requests = requests.get(),
                    resume = resume,
                    elapsedNanos = SystemClock::elapsedRealtimeNanos,
                )
                pusher.run()
            }
        }
    }
}
