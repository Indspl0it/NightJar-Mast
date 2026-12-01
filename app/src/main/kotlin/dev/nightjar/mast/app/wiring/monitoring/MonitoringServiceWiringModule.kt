package dev.nightjar.mast.app.wiring.monitoring

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.bringup.appStarts
import dev.nightjar.mast.app.wiring.hook.HookHubLink
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.runtime.RecorderPrefs
import dev.nightjar.mast.ui.settings.home.MonitoringSwitch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Wires the monitoring foreground service.
 *
 * The start task runs at every process start (a normal launch, a boot, a wake by the root bridge,
 * a bind by a hooked process). It reads the monitoring setting and starts or stops the service from
 * it, then follows the setting. The Settings screen writes the setting ([MonitoringSwitch]). More
 * events can start a service that the system refused earlier: the app comes to the foreground, the
 * root bridge wakes the app after a modem restart (see `ModemRestartWakeReceiver`), and a hooked
 * process links to the app ([hookBinds]). The state of the service goes to the health registry as the
 * component [HEALTH_COMPONENT]: a refused start shows as something that NightJar cannot see.
 *
 * Android lets an app start a foreground service from the background only in some cases. Three of
 * them cover this app: the process starts for `BOOT_COMPLETED`, the app is on the battery
 * optimization allow-list (`BackgroundExemption` puts it there), and the app has a visible
 * activity. Where none of them applies, the start is refused and the health state says so.
 */
@Module
@InstallIn(SingletonComponent::class)
object MonitoringServiceWiringModule {

    /** The component of the monitoring service in the health registry. */
    const val HEALTH_COMPONENT: String = "monitoring_service"

    /** The reason key (a string resource) of a monitoring service that is switched off. */
    const val REASON_OFF: String = "health_source_monitoring_service_off"

    /** The reason key (a string resource) of a monitoring service that the system refused. */
    const val REASON_REFUSED: String = "health_source_monitoring_service_refused"

    /** The reason key (a string resource) of a monitoring service that the system stopped. */
    const val REASON_STOPPED: String = "health_source_monitoring_service_stopped"

    @Provides
    @Singleton
    fun monitoringSignals(): MonitoringSignals = MonitoringSignals()

    @Provides
    @Singleton
    fun monitoringForegroundPort(@ApplicationContext context: Context): MonitoringForegroundPort =
        AndroidMonitoringForegroundPort(context)

    /**
     * The monitoring switch of the Settings screen. It writes the same setting that the service
     * controller and the recorder follow, so a tap stops or starts both at once.
     */
    @Provides
    fun monitoringSwitch(preferences: PreferenceStore): MonitoringSwitch = object : MonitoringSwitch {
        override val on: Flow<Boolean> = preferences.get(RecorderPrefs.MONITORING_ON)

        override suspend fun set(on: Boolean) = preferences.set(RecorderPrefs.MONITORING_ON, on)
    }

    /**
     * The wakes: the app comes to the foreground, the root bridge wakes the app, and a hooked
     * process links to the app (a bind). The hook link is built only when the controller starts
     * to collect, in the start task.
     */
    @Provides
    @Singleton
    fun monitoringServiceController(
        preferences: PreferenceStore,
        signals: MonitoringSignals,
        port: MonitoringForegroundPort,
        hookLink: Provider<HookHubLink>,
    ): MonitoringServiceController = MonitoringServiceController(
        monitoringOn = preferences.get(RecorderPrefs.MONITORING_ON),
        wakes = merge(signals.wakes, appStarts(), flow { emitAll(hookBinds(hookLink.get().processes)) }),
        serviceFailed = signals.serviceFailures,
        port = port,
        serviceStopped = signals.serviceStops,
    )

    @Provides
    @IntoSet
    fun monitoringServiceTask(
        controller: Provider<MonitoringServiceController>,
        registry: Provider<HealthRegistry>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "monitoring_service"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val started = controller.get()
            val health = registry.get()
            scope.launch {
                started.state.collect { report(health, it) }
            }
            started.start(scope)
        }
    }

    /** Reports [state] to [registry]. [MonitoringServiceState.NOT_DECIDED] reports nothing. */
    internal fun report(registry: HealthRegistry, state: MonitoringServiceState) {
        val health = when (state) {
            MonitoringServiceState.NOT_DECIDED -> return
            MonitoringServiceState.RUNNING -> PipelineHealth(SourceState.LIVE)
            MonitoringServiceState.OFF -> PipelineHealth(SourceState.OFF, REASON_OFF)
            MonitoringServiceState.REFUSED -> PipelineHealth(SourceState.OFF, REASON_REFUSED)
            MonitoringServiceState.STOPPED -> PipelineHealth(SourceState.OFF, REASON_STOPPED)
        }
        registry.report(HEALTH_COMPONENT, health)
    }
}
