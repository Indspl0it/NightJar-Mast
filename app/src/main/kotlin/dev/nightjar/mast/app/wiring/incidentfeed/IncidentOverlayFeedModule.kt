package dev.nightjar.mast.app.wiring.incidentfeed

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.read.IncidentStream
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import dev.nightjar.mast.policy.triggers.incident.IncidentOverlays
import kotlinx.coroutines.CoroutineScope
import javax.inject.Provider

/**
 * Feeds the incident changes of the correlator to the reactive incident overlays, with the
 * current level and the radio-off opt-in of the user overrides. The graph is taken as [Provider]s,
 * so it is built in [AppStartTask.start].
 */
@Module
@InstallIn(SingletonComponent::class)
object IncidentOverlayFeedModule {

    @Provides
    @IntoSet
    fun incidentOverlayFeedTask(
        stream: Provider<IncidentStream>,
        overlays: Provider<IncidentOverlays>,
        repository: Provider<PolicyStateRepository>,
        overrides: Provider<ShieldOverrideStore>,
        clock: Provider<PolicyClock>,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "policy_incident_overlay_feed"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val shieldOverrides = overrides.get()
            val policyRepository = repository.get()
            val wall = clock.get()
            IncidentOverlayFeed(
                updates = { stream.get().updates() },
                overlays = overlays.get(),
                policy = { sim -> policyRepository.load(sim) },
                radioOffOptedIn = { IncidentOverlayFeed.radioOffOptIn(shieldOverrides.forSim(SimSlot.DEVICE)) },
                wallMs = wall::wallMs,
                resume = resume,
            ).start(scope)
        }
    }
}
