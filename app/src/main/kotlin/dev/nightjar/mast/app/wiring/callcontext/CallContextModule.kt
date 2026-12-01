package dev.nightjar.mast.app.wiring.callcontext

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.policy.reconcile.schedule.CallEndedTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import kotlinx.coroutines.CoroutineScope
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the one [CallContext] of the app.
 *
 * It reads the framework call state with its own registration (public framework APIs, the phone
 * state permission) and the call-state events of the bus. The same framework registration also
 * publishes each call change on the bus. It starts when it is first built, in the app-start scope.
 * It only reads. The one call rule (no change while a call is active) is a check in the apply path,
 * and the reconciler runs once when the call ends.
 */
@Module
@InstallIn(SingletonComponent::class)
object CallContextModule {

    @Provides
    @Singleton
    fun liveCallContext(
        @ApplicationContext context: Context,
        @AppStartScope scope: CoroutineScope,
        bus: EventBus,
        resume: ResumeSignal,
        invoker: RootBinderInvoker,
    ): LiveCallContext {
        val framework = AndroidCallStateSource(context)
        return LiveCallContext(
            scope = scope,
            bus = bus,
            callStates = CallEventPublishing.source(framework, bus, scope, RootBinderEmergencyCallFlag(invoker)),
            resume = resume,
        ).also { it.start() }
    }

    @Provides
    @Singleton
    fun callContext(context: LiveCallContext): CallContext = context

    /**
     * Builds the call context at app start, so the framework registration is live before the first
     * change, and the detectors get the call events from the first call.
     */
    @Provides
    @IntoSet
    fun callContextStartTask(calls: Provider<CallContext>): AppStartTask = object : AppStartTask {
        override val name: String = "call_context"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            calls.get()
        }
    }

    /** The end of the last call starts one pass, so the changes that were skipped during the call land. */
    @Provides
    @IntoSet
    fun callEndedTriggerSource(calls: CallContext): ReconcileTriggerSource = CallEndedTriggerSource(calls)
}
