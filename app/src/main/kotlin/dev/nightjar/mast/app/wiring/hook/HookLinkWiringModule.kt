package dev.nightjar.mast.app.wiring.hook

import android.content.Context
import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.alerts.R as AlertsR
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel
import dev.nightjar.mast.hook.host.HookAnnounce
import dev.nightjar.mast.hook.host.HookFramework
import dev.nightjar.mast.hook.host.HookHost
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Wires the app-to-hook direction of the hook hub: the policy table and the
 * prompts ([HookHubLink]). It provides the [HookPolicyChannel], and
 * starts the link at app start.
 */
@Module
@InstallIn(SingletonComponent::class)
object HookLinkWiringModule {
    /** The name of the app-start task in logs. */
    const val TASK_NAME: String = "hook_link"

    /** The file of the accepted hook policy, in the no-backup folder. */
    private const val POLICY_FILE: String = "hook-policy.txt"

    @Provides
    @Singleton
    fun hookHubLink(
        @ApplicationContext context: Context,
        @AppStartScope scope: CoroutineScope,
        @IoDispatcher io: CoroutineDispatcher,
    ): HookHubLink {
        // Without the context every caller check of the hub fails. Attaching again is safe.
        HookHost.attach(context)
        // The accepted policy survives app restarts, as the snapshot in the hooked processes does.
        val store = FileHookPolicyStore(File(context.noBackupFilesDir, POLICY_FILE))
        // The binder push to the hooked processes and the file write run on the IO dispatcher.
        // The framework flag turns "no process linked yet" after an app start into LOADING, not ABSENT.
        return HookHubLink(
            HubHookPort(HookHost.hub),
            scope,
            SystemClock::elapsedRealtimeNanos,
            store,
            io = io,
            frameworkLoaded = HookFramework::loadedInThisProcess,
        )
    }

    @Provides
    fun hookPolicyChannel(link: HookHubLink): HookPolicyChannel = link

    /** A new hook that links to this app starts a pass, so the changes that waited for it run. */
    @Provides
    @IntoSet
    fun hookReadyTriggerSource(link: HookHubLink): ReconcileTriggerSource = HookReadyTriggerSource.of(link)

    /** The prompt for a held operation: a heads-up notification with Allow and Block. */
    @Provides
    @Singleton
    fun hookPromptNotifier(
        @ApplicationContext context: Context,
        link: Provider<HookHubLink>,
        @AppStartScope scope: CoroutineScope,
    ): HookPromptNotifier = HookPromptNotifier(
        AndroidHookPromptPoster(context, AlertsR.drawable.nj_alert_small_icon),
    ) { requestId, decision ->
        // The poster could not show the prompt: the answer leaves the binder thread of the hook.
        scope.launch { link.get().answer(requestId, decision) }
    }

    /** The notice of a hook outcome that the hook asks the app to tell the user. */
    @Provides
    @Singleton
    fun hookOutcomePoster(@ApplicationContext context: Context): HookOutcomePoster =
        AndroidHookOutcomePoster(context, AlertsR.drawable.nj_alert_small_icon)

    @Provides
    @IntoSet
    fun hookLinkTask(
        @ApplicationContext context: Context,
        link: Provider<HookHubLink>,
        notifier: Provider<HookPromptNotifier>,
        outcomes: Provider<HookOutcomePoster>,
        bus: Provider<EventBus>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = TASK_NAME
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val hookLink = link.get()
            // The prompt receiver first, so a prompt that comes right after the start is shown.
            hookLink.setPromptSink(notifier.get())
            // The outcome notices follow hook events: no timer.
            hookLink.setOutcomeSink { note -> outcomes.get().post(note) }
            // The manifest events give the health of each hook. The bus is an event stream: no timer.
            val manifests = EventFilter(types = setOf(EventType.GENERIC))
            scope.launch { bus.get().events(manifests).collect { hookLink.onHookEvent(it) } }
            hookLink.start()
            // The hooks have no timer: this broadcast is the event that links them to this process.
            HookAnnounce.send(context)
        }
    }
}
