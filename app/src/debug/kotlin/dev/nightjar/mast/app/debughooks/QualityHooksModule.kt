package dev.nightjar.mast.app.debughooks

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.debughooks.BuildValueOverride
import dev.nightjar.mast.app.wiring.debughooks.NotifierDecorator
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.quality.ota.BuildOverride
import dev.nightjar.mast.quality.perf.AlertLatencyProbe
import dev.nightjar.mast.quality.perf.ProbingNotifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Provider

/**
 * Debug builds only. Joins the quality test hooks to the app:
 * - the alert latency probe wraps the incident notifier and reads the triggering events of the bus;
 * - the build override gives the update check a fake fingerprint and modem build ID when a test
 *   set one.
 * The test control provider of the quality module reads the probe, the override and the
 * capability registry through its own entry point. Release builds have none of this.
 */
@Module
@InstallIn(SingletonComponent::class)
object QualityHooksModule {
    private const val TAG: String = "QualityHooks"

    @Provides
    fun notifierDecorator(probe: AlertLatencyProbe): NotifierDecorator =
        NotifierDecorator { notifier -> ProbingNotifier(notifier, probe) }

    @Provides
    fun buildValueOverride(override: BuildOverride): BuildValueOverride = object : BuildValueOverride {
        override fun fingerprint(real: String?): String? = override.fingerprint(real)

        override fun extBuildId(real: String?): String? = override.extBuildId(real)
    }

    /** Feeds the probe from the bus, built in [AppStartTask.start], after the context bus. */
    @Provides
    @IntoSet
    fun alertProbeTask(
        probe: Provider<AlertLatencyProbe>,
        bus: Provider<EventBus>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "debug_alert_probe"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val watcher = probe.get()
            val events = bus.get()
            scope.launch {
                try {
                    watcher.watch(events)
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    // The measurement must never change what the app does.
                    NjLog.w(TAG, "The alert probe stopped reading the bus.", e)
                }
            }
        }
    }
}
