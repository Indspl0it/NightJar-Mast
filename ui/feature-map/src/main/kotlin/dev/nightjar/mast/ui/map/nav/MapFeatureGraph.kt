package dev.nightjar.mast.ui.map.nav

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.screen
import dev.nightjar.mast.ui.map.ui.MapRoute
import javax.inject.Inject

/** The map tab destination. The tower screen adds its own graph. */
class MapFeatureGraph @Inject constructor() : FeatureGraph {
    override val id: String = "map"

    override fun register(registry: DestinationRegistry) {
        registry.screen<Route.Map> { route, navigator -> MapRoute(route, navigator) }
    }
}

/** Adds the map graph to the app navigation. */
@Module
@InstallIn(SingletonComponent::class)
abstract class MapGraphModule {
    @Binds
    @IntoSet
    abstract fun mapGraph(graph: MapFeatureGraph): FeatureGraph
}
