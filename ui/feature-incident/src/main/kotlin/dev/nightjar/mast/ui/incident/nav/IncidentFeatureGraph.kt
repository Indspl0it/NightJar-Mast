package dev.nightjar.mast.ui.incident.nav

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.screen
import dev.nightjar.mast.ui.incident.detail.ui.IncidentRoute
import javax.inject.Inject

/** The incident screen destination. Evidence and export add their own graphs. */
class IncidentFeatureGraph @Inject constructor() : FeatureGraph {
    override val id: String = "incident"

    override fun register(registry: DestinationRegistry) {
        registry.screen<Route.Incident> { route, navigator ->
            IncidentRoute(route, navigator)
        }
    }
}

/** Adds the incident graph to the app navigation. */
@Module
@InstallIn(SingletonComponent::class)
abstract class IncidentGraphModule {
    @Binds
    @IntoSet
    abstract fun incidentGraph(graph: IncidentFeatureGraph): FeatureGraph
}
