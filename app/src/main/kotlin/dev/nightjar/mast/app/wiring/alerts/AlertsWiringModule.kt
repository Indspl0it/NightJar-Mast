package dev.nightjar.mast.app.wiring.alerts

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.alerts.system.NoticeKey
import dev.nightjar.mast.alerts.system.NoticeSink
import dev.nightjar.mast.alerts.system.SystemNotice
import dev.nightjar.mast.alerts.system.SelfAlertGate
import kotlinx.coroutines.CoroutineDispatcher
import dev.nightjar.mast.ui.settings.notifications.SelfAlertSwitches
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.alerts.system.SystemNotices
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.replay.pipeline.correlation.NotificationIntentPort
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import dev.nightjar.mast.enforcement.snapshot.UnsavedPriors
import dev.nightjar.mast.store.api.StoreHealth
import dev.nightjar.mast.store.db.StoreHealthMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Provider
import javax.inject.Singleton
import dev.nightjar.mast.alerts.R as AlertsR
import dev.nightjar.mast.alerts.system.PostResult as SystemPostResult

/**
 * Starts the system notices that follow app state: the store health, and the notice for a
 * protective change that failed. A corrupt store, or a store key that is lost, shows the health
 * notice. A store that opens again removes it.
 *
 * The correlator's [NotificationIntentPort] bound here posts nothing: the alert pipeline posts the
 * incident alerts.
 */
@Module
@InstallIn(SingletonComponent::class)
object AlertsWiringModule {

    /**
     * The correlator's notification intents. They post nothing: the alert pipeline
     * ([AlertPipelineWiringModule]) is the one path that posts incident alerts, from the incident
     * changes, so an incident never gets two alerts. The correlator still makes the intents, and
     * the replay keeps them in its result.
     */
    @Provides
    @Singleton
    fun notificationIntentPort(): NotificationIntentPort = NotificationIntentPort { }

    /** The two switches for the alerts about NightJar itself: one store for the screen and the notices. */
    @Provides
    @Singleton
    fun sharedSelfAlertSwitches(
        @ApplicationContext context: Context,
        @IoDispatcher io: CoroutineDispatcher,
    ): SharedSelfAlertSwitches = SharedSelfAlertSwitches(
        preferences = lazy {
            runCatching { context.getSharedPreferences(SharedSelfAlertSwitches.FILE, Context.MODE_PRIVATE) }.getOrNull()
        },
        io = io,
    )

    @Provides
    fun selfAlertGate(switches: SharedSelfAlertSwitches): SelfAlertGate = switches

    @Provides
    fun selfAlertSwitches(switches: SharedSelfAlertSwitches): SelfAlertSwitches = switches

    @Provides
    @IntoSet
    fun storeHealthNoticeTask(
        health: Provider<StoreHealth>,
        keyLoss: Provider<StoreHealthMonitor>,
        notices: Provider<SystemNotices>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "store_health_notice"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val shown = notices.get()
            StoreHealthNotices(
                states = health.get().state,
                post = { shown.post(it) },
                cancel = { shown.cancel(NoticeKey.Health) },
                keyLost = keyLoss.get().storeKeyLost,
            ).start(scope)
        }
    }

    /**
     * Shows "<change> failed" for each failed protective change of the enforcement runtime, through
     * the system notices: one notice per feature and SIM. The runtime is resolved at start, on the
     * start-up thread, never during graph creation.
     */
    @Provides
    @IntoSet
    fun changeFailedNoticeTask(
        runtime: Provider<EnforcementRuntime>,
        notices: Provider<SystemNotices>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "change_failed_notice"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val shown = notices.get()
            ChangeFailedNotices(runtime.get().notices) { notice ->
                // A post never throws. A failed one is logged once; nothing posts it again.
                if (shown.post(ChangeFailedNotices.noticeOf(notice)) == SystemPostResult.FAILED) {
                    NjLog.w(ChangeFailedNotices.TAG, "The change failed notice could not be posted.")
                }
            }.start(scope)
        }
    }

    /**
     * Shows "old setting not saved" for each change that ran without a saved old value. The
     * change was made; the notice says that Restore everything cannot put it back.
     */
    @Provides
    @IntoSet
    fun unsavedPriorNoticeTask(
        @ApplicationContext context: Context,
        unsaved: Provider<UnsavedPriors>,
        sink: Provider<NoticeSink>,
        gate: SelfAlertGate,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "unsaved_prior_notice"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val notifier = UnsavedPriorNotifier(context, sink.get(), AlertsR.drawable.nj_alert_small_icon, gate)
            UnsavedPriorNotices(unsaved.get().events) { notifier.post(it) }.start(scope)
        }
    }
}

/**
 * Shows the health notice while the store is corrupt or its key is lost, and removes it when the
 * store opens again. `RECOVERING` changes nothing: a retry is under way. While a store key is lost
 * ([keyLost]), the notice names the one way on: "start fresh" on the Health screen.
 *
 * @param post posts the notice. It must not throw (the system notices never do).
 * @param cancel removes the notice. It must not throw.
 * @param keyLost true while a store key is lost.
 */
internal class StoreHealthNotices(
    private val states: Flow<StoreHealth.State>,
    private val post: (SystemNotice) -> Unit,
    private val cancel: () -> Unit,
    private val keyLost: Flow<Boolean> = flowOf(false),
) {
    private val started = AtomicBoolean(false)

    /** Starts in [scope]. A second call does nothing and returns null. */
    fun start(scope: CoroutineScope): Job? {
        if (!started.compareAndSet(false, true)) return null
        return scope.launch {
            var shown = false
            combine(states, keyLost) { state, lost -> state to lost }.distinctUntilChanged().collect { (state, lost) ->
                when (state) {
                    StoreHealth.State.CORRUPT -> {
                        // The same notice key: a key-lost notice replaces the plain one.
                        post(SystemNotice.HealthDegraded(if (lost) SystemNotice.HealthDegraded.REASON_STORE_KEY_LOST else REASON_STORE))
                        shown = true
                    }
                    StoreHealth.State.OPEN -> if (shown) {
                        cancel()
                        shown = false
                    }
                    StoreHealth.State.RECOVERING -> Unit
                }
            }
        }
    }

    companion object {
        /** The reason key of the store health notice. It is never shown. */
        const val REASON_STORE: String = "store_unavailable"
    }
}
