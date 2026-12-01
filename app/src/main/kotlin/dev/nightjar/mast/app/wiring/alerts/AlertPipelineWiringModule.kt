package dev.nightjar.mast.app.wiring.alerts

import android.app.NotificationManager
import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.alerts.digest.DigestPoster
import dev.nightjar.mast.alerts.digest.DigestScheduler
import dev.nightjar.mast.alerts.digest.SystemDigestAlarm
import dev.nightjar.mast.alerts.mute.MuteRepository
import dev.nightjar.mast.alerts.mute.SystemTimeChanges
import dev.nightjar.mast.alerts.pipeline.AlertPipeline
import dev.nightjar.mast.alerts.pipeline.LogDigestStore
import dev.nightjar.mast.alerts.post.AlertPoster
import dev.nightjar.mast.alerts.post.SystemPostSink
import dev.nightjar.mast.alerts.settings.AlertSettingsStore
import dev.nightjar.mast.alerts.settings.DataStoreAlertSettingsStore
import dev.nightjar.mast.app.wiring.debughooks.DebugHooks
import dev.nightjar.mast.app.wiring.debughooks.NotifierDecorator
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.IncidentStream
import dev.nightjar.mast.core.api.service.control.Notifier
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.detection.runtime.compile.AssetManagerAnalyzerSource
import dev.nightjar.mast.replay.pipeline.correlation.DescriptorIndex
import dev.nightjar.mast.store.api.MuteDao
import dev.nightjar.mast.store.api.NotificationLogDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.Optional
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Builds and starts the alert pipeline: the one path that posts incident alerts.
 *
 * - Input: the incident changes of the correlation pipeline ([IncidentStream]). The pipeline decides each alert with the alert settings and the active
 *   mutes, posts it through the alerts module's poster, and writes each decision to the
 *   `notifications` table.
 * - The correlator's notification intents no longer post (see
 *   [AlertsWiringModule.notificationIntentPort]), so an incident never gets two alerts.
 * - The incident notifier of the alerts module is only the fallback of the poster, under the same
 *   tag and ID.
 * - The rate state is kept in a private file, so the heads-up limits and held alerts stay over a
 *   restart.
 * - It starts as an app-start task after the recorder, with the mute repository.
 */
@Module
@InstallIn(SingletonComponent::class)
object AlertPipelineWiringModule {

    /** The pipeline starts after the correlation pipeline that feeds it. */
    const val ALERT_PIPELINE_ORDER: Int = AppStartOrder.RECORDER + 30

    /** The file of the saved rate state, under the app's private files folder. */
    const val STATE_FILE: String = "alerts/alert_rate_state.txt"

    @Provides
    @Singleton
    fun alertSettingsStore(
        @ApplicationContext context: Context,
        @AppStartScope scope: CoroutineScope,
    ): AlertSettingsStore = DataStoreAlertSettingsStore.create(context, scope)

    @Provides
    @Singleton
    fun muteRepository(
        dao: MuteDao,
        @AppStartScope scope: CoroutineScope,
    ): MuteRepository = MuteRepository(StoreMuteLog(dao), scope, System::currentTimeMillis)

    /**
     * The morning digest of the alerts that the Fewer frequency holds. The pipeline arms its alarm
     * when it holds an alert ([AlertPipeline] `onHeldForDigest`). With nothing held, no alarm is set.
     */
    @Provides
    @Singleton
    fun digestScheduler(
        @ApplicationContext context: Context,
        settings: AlertSettingsStore,
        incidents: IncidentReader,
        log: NotificationLogDao,
        preferences: PreferenceStore,
        clock: Clock,
        @AppStartScope scope: CoroutineScope,
    ): DigestScheduler = DigestScheduler(
        store = LogDigestStore(StoreNotificationLog(log), incidents),
        sink = DigestPoster(context, SystemPostSink(context)),
        alarm = SystemDigestAlarm(context),
        settings = alertSettingsWithSwitches(settings.settings, preferences),
        scope = scope,
        nowMs = clock::wallMs,
    )

    @Provides
    @Singleton
    fun alertPipeline(
        @ApplicationContext context: Context,
        stream: IncidentStream,
        settings: AlertSettingsStore,
        mutes: MuteRepository,
        notifier: Provider<Notifier>,
        decorator: Optional<NotifierDecorator>,
        log: NotificationLogDao,
        clock: Clock,
        preferences: PreferenceStore,
        digest: DigestScheduler,
        @AppStartScope scope: CoroutineScope,
    ): AlertPipeline {
        val poster = AlertPoster(context, SystemPostSink(context))
        val content = IncidentAlertContent(
            descriptors = {
                val index = DescriptorIndex.build(AssetManagerAnalyzerSource(context.assets))
                check(!index.listingFailed) { "The analyzer folder cannot be listed." }
                index::descriptorFor
            },
            io = Dispatchers.IO,
        )
        val post = PipelineAlertPost(
            poster = poster::post,
            content = content::build,
            fallback = DebugHooks.decorate(LazyNotifier(notifier), decorator.orElse(null)),
            wallMs = System::currentTimeMillis,
        )
        val manager = context.getSystemService(NotificationManager::class.java)
        return AlertPipeline(
            updates = stream.updates(),
            // The stored frequency and digest time, with the verdict switches of the Notifications screen.
            settings = alertSettingsWithSwitches(settings.settings, preferences),
            mutes = mutes.active,
            post = post,
            log = StoreNotificationLog(log),
            stateStore = FileAlertStateStore(File(context.filesDir, STATE_FILE), Dispatchers.IO),
            // An error, or no manager, reads as blocked.
            notificationsEnabled = { manager?.areNotificationsEnabled() ?: false },
            clock = clock,
            scope = scope,
            onHeldForDigest = digest::onItemHeld,
        )
    }

    @Provides
    @IntoSet
    fun alertPipelineTask(
        @ApplicationContext context: Context,
        pipeline: Provider<AlertPipeline>,
        mutes: Provider<MuteRepository>,
        digest: Provider<DigestScheduler>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "alert_pipeline"
        override val order: Int = ALERT_PIPELINE_ORDER

        override fun start() {
            mutes.get().start()
            val scheduler = digest.get()
            scheduler.start()
            // A change of the clock or of the time zone moves the armed alarm to the digest time.
            scope.launch { SystemTimeChanges.of(context).collect { scheduler.reschedule() } }
            pipeline.get().start()
        }
    }
}

/** Resolves the incident notifier on first use, never during graph creation. */
internal class LazyNotifier(provider: Provider<Notifier>) : Notifier {
    private val target by lazy { provider.get() }

    override suspend fun post(alert: AlertRequest) = target.post(alert)

    override suspend fun resolve(incidentId: IncidentId) = target.resolve(incidentId)

    override suspend fun cancel(incidentId: IncidentId) = target.cancel(incidentId)
}
