package dev.nightjar.mast.app.wiring.resume

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.bringup.appStarts
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Provides the [ResumeSignal] and feeds it from three event sources: the app comes to the
 * foreground, the user unlocks the phone, the bridge session comes up. There is no timer.
 */
@Module
@InstallIn(SingletonComponent::class)
object ResumeWiringModule {
    @Provides
    @Singleton
    fun resumeSignal(): ResumeSignal = ResumeSignal()

    @Provides
    @IntoSet
    fun resumeFeedTask(
        @ApplicationContext context: Context,
        signal: ResumeSignal,
        client: Provider<BridgeClient>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "resume_signal"
        override val order: Int = AppStartOrder.CAPABILITY_WIRING

        override fun start() {
            appStarts().onEach { signal.fire() }.launchIn(scope)
            userPresent(context).onEach { signal.fire() }.launchIn(scope)
            // Each new bridge session: the state is UP and the session number is new.
            client.get().health
                .filter { it.state == BridgeState.UP }
                .map { it.sessionId }
                .distinctUntilChanged()
                .onEach { signal.fire() }
                .launchIn(scope)
        }
    }

    /** One value each time the user unlocks the phone. The receiver is removed when the flow ends. */
    internal fun userPresent(context: Context): Flow<Unit> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_USER_PRESENT) trySend(Unit)
            }
        }
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_PRESENT), Context.RECEIVER_NOT_EXPORTED)
        awaitClose { context.unregisterReceiver(receiver) }
    }
}
