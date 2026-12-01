package dev.nightjar.mast.app.wiring.surface

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.alerts.mute.SystemTimeChanges
import dev.nightjar.mast.alerts.state.ProtectionStateAggregator
import dev.nightjar.mast.app.wiring.health.RegistryHealthFeed
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.dal.api.provider.SimProvider
import dev.nightjar.mast.downloader.guard.NetworkGuard
import dev.nightjar.mast.downloader.report.DownloadLogRetention
import dev.nightjar.mast.recorder.runtime.RecorderPrefs
import dev.nightjar.mast.store.api.RetentionRule
import dev.nightjar.mast.ui.surface.tile.TileUpdateTrigger
import dev.nightjar.mast.ui.surface.widget.WidgetUpdateTrigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Wires the quick settings tile, the home screen widget, the network guard and the download log
 * retention.
 *
 * - The surface state is the protection state of the alerts module ([ProtectionStateAggregator])
 *   over the open incidents, the stored policies, the SIM slots with their last network type, the
 *   tier, the monitoring setting and the monitoring health. The application
 *   gives it to the tile and the widget ([SurfaceEntryPoint]).
 * - At start, the tile and the widget triggers follow the surface state, so both show each change
 *   without polling.
 * - At start, the network guard adds the untagged-socket check in debug builds. It runs after the
 *   debug strict mode task, which sets a new process policy, and keeps that policy.
 * - The download log retention rule joins the store retention rules.
 */
@Module
@InstallIn(SingletonComponent::class)
object SurfaceWiringModule {

    /** After the debug strict mode task (order 0) and before the store start. */
    const val NETWORK_GUARD_ORDER: Int = 10

    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun surfaceProtectionSource(
        @ApplicationContext context: Context,
        incidents: Provider<IncidentStore>,
        policies: Provider<PolicyStateStore>,
        sims: Provider<SimProvider>,
        bus: Provider<EventBus>,
        capabilities: Provider<CapabilityRegistry>,
        preferences: Provider<PreferenceStore>,
        health: Provider<RegistryHealthFeed>,
        resume: ResumeSignal,
        seen: SurfaceSeen,
        @AppStartScope scope: CoroutineScope,
    ): SurfaceProtectionSource = SurfaceProtectionSource(
        states = {
            ProtectionStateAggregator(
                openIncidents = incidents.get().observeOpen(),
                policies = policies.get().observe(),
                sims = SurfaceProtectionSource.sims(sims.get().slots, SurfaceProtectionSource.netTypes(bus.get())),
                tier = capabilities.get().tier,
                monitoringOn = preferences.get().get(RecorderPrefs.MONITORING_ON),
                // The light monitoring flow: registry states only, no store read and no root call.
                health = health.get().monitoring(),
                nowMs = System::currentTimeMillis,
                rechecks = merge(SystemTimeChanges.of(context), seen.events(context), resume.generation.map { }),
            ).state()
        },
        scope = scope,
        resume = resume,
        bands = { SurfaceProtectionSource.servingBands(bus.get()) },
    )

    /** Built in [AppStartTask.start]. */
    @Provides
    @IntoSet
    fun surfaceTriggerTask(
        @ApplicationContext context: Context,
        source: Provider<SurfaceProtectionSource>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "surface_triggers"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val states = source.get().states()
            TileUpdateTrigger(context).launchIn(scope, states)
            WidgetUpdateTrigger(context).launchIn(scope, states)
        }
    }

    @Provides
    @IntoSet
    fun networkGuardTask(@ApplicationContext context: Context): AppStartTask = object : AppStartTask {
        override val name: String = "network_guard"
        override val order: Int = NETWORK_GUARD_ORDER

        override fun start() {
            NetworkGuard.install(context)
        }
    }

    @Provides
    @IntoSet
    fun downloadLogRetentionRule(): RetentionRule = DownloadLogRetention.rule
}

/** What the application reads from the graph to give the surface state. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface SurfaceEntryPoint {
    fun surfaceProtectionSource(): SurfaceProtectionSource

    fun surfaceSeen(): SurfaceSeen
}
